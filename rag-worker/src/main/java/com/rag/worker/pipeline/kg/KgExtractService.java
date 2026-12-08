package com.rag.worker.pipeline.kg;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.api.infrastructure.graph.GraphModels;
import com.rag.api.infrastructure.graph.GraphStore;
import com.rag.api.infrastructure.persistence.entity.ChunkEntity;
import com.rag.api.infrastructure.persistence.entity.DocumentEntity;
import com.rag.api.infrastructure.persistence.entity.KnowledgeBaseEntity;
import com.rag.api.infrastructure.persistence.entity.ModelEntity;
import com.rag.api.infrastructure.persistence.mapper.ChunkMapper;
import com.rag.api.infrastructure.persistence.mapper.DocumentMapper;
import com.rag.worker.infrastructure.llm.KgLlmClient;
import com.rag.worker.pipeline.StoppedException;
import com.rag.worker.pipeline.TokenCounter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 文档知识图谱抽取服务：
 * - 将相邻短 CHILD 切片按 TokenCounter 合并为批次（目标 1000~1500 tokens），显著降低 LLM 调用次数；
 * - 调用租户 CHAT 模型输出结构化实体与关系 JSON（兼容 Markdown 代码块包裹与字段裁剪）；
 * - 单批失败跳过不拖垮整篇文档；落库前先清理该文档历史 AUTO 证据，保证重抽取幂等。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KgExtractService {

    private static final List<String> DEFAULT_ENTITY_TYPES =
            List.of("人物", "组织", "产品", "系统", "概念", "文档", "事件", "指标");

    private final ChunkMapper chunkMapper;
    private final DocumentMapper documentMapper;
    private final KgLlmClient kgLlmClient;
    private final GraphStore graphStore;
    private final TokenCounter tokenCounter;
    private final ObjectMapper objectMapper;

    @Value("${rag.worker.kg.batch-max-tokens:1500}")
    private int batchMaxTokens = 1500;

    @Value("${rag.worker.kg.batch-concurrency:2}")
    private int batchConcurrency = 2;

    public record ExtractSummary(int batchCount, int failedBatches, int entityCount, int relationCount) {
    }

    public ExtractSummary extractDocument(DocumentEntity doc, KnowledgeBaseEntity kb, ModelEntity chatModel) {
        if (!graphStore.isAvailable()) {
            throw new IllegalStateException("知识图谱服务（Neo4j）暂不可用");
        }
        List<ChunkEntity> chunks = chunkMapper.selectChildrenByDocumentId(doc.getId());
        if (chunks == null || chunks.isEmpty()) {
            graphStore.deleteByDocument(doc.getTenantId(), kb.getId(), doc.getId());
            return new ExtractSummary(0, 0, 0, 0);
        }

        List<ChunkBatch> batches = mergeBatches(chunks, Math.max(400, batchMaxTokens));
        if (batches.isEmpty()) {
            graphStore.deleteByDocument(doc.getTenantId(), kb.getId(), doc.getId());
            return new ExtractSummary(0, 0, 0, 0);
        }

        List<String> entityTypes = parseEntityTypes(kb.getKgEntityTypes());
        String systemPrompt = buildSystemPrompt(entityTypes);

        List<GraphModels.ChunkExtraction> extractions =
                Collections.synchronizedList(new ArrayList<>());
        AtomicInteger failedBatches = new AtomicInteger();
        AtomicInteger totalEntities = new AtomicInteger();
        AtomicInteger totalRelations = new AtomicInteger();

        int concurrency = Math.max(1, Math.min(batchConcurrency, batches.size()));
        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        try {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < batches.size(); i++) {
                final int index = i;
                futures.add(pool.submit(() -> {
                    checkStop(doc.getId());
                    ChunkBatch batch = batches.get(index);
                    try {
                        String userPrompt = "文档名称：" + doc.getFileName() + "\n文本内容：\n" + batch.text();
                        String raw = kgLlmClient.extractJson(
                                chatModel.getBaseUrl(), chatModel.getApiKey(), chatModel.getModel(),
                                systemPrompt, userPrompt);
                        GraphModels.ChunkExtraction parsed = parseExtractionJson(raw, batch.chunkIds());
                        if (parsed != null && (!parsed.entities().isEmpty() || !parsed.relations().isEmpty())) {
                            extractions.add(parsed);
                            totalEntities.addAndGet(parsed.entities().size());
                            totalRelations.addAndGet(parsed.relations().size());
                        }
                    } catch (StoppedException e) {
                        throw e;
                    } catch (Exception e) {
                        failedBatches.incrementAndGet();
                        log.warn("图谱单批抽取失败（跳过继续）doc={} batch={}/{}: {}",
                                doc.getId(), index + 1, batches.size(), e.getMessage());
                    }
                    return null;
                }));
            }
            for (Future<?> future : futures) {
                try {
                    future.get();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("知识图谱抽取被中断", e);
                } catch (ExecutionException e) {
                    if (e.getCause() instanceof StoppedException se) {
                        throw se;
                    }
                    log.warn("图谱批次任务异常 doc={}: {}",
                            doc.getId(), e.getCause() == null ? null : e.getCause().getMessage());
                }
            }
        } finally {
            pool.shutdownNow();
        }

        if (failedBatches.get() == batches.size() && batches.size() > 0) {
            throw new IllegalStateException("文档全部 " + batches.size() + " 个切片批次图谱抽取均失败");
        }

        // 幂等重抽取：先清理该文档历史证据并回收孤儿 AUTO 节点/边，再写入本次结果
        graphStore.deleteByDocument(doc.getTenantId(), kb.getId(), doc.getId());
        if (!extractions.isEmpty()) {
            graphStore.upsertDocumentGraph(doc.getTenantId(), kb.getId(), doc.getId(), extractions);
        }
        return new ExtractSummary(batches.size(), failedBatches.get(), totalEntities.get(), totalRelations.get());
    }

    /** 合并相邻短切片为抽取批次，跳过无有效文本的纯图切片。 */
    List<ChunkBatch> mergeBatches(List<ChunkEntity> chunks, int maxTokens) {
        List<ChunkBatch> result = new ArrayList<>();
        List<Long> ids = new ArrayList<>();
        StringBuilder sb = new StringBuilder();
        int tokens = 0;

        for (ChunkEntity c : chunks) {
            if (c == null || c.getContent() == null || c.getContent().isBlank()) {
                continue;
            }
            if ("IMAGE".equalsIgnoreCase(c.getContentType()) && c.getContent().trim().length() < 20) {
                continue;
            }
            String text = c.getContent().trim();
            int t = Math.max(1, tokenCounter.count(text));
            if (!ids.isEmpty() && tokens + t > maxTokens) {
                result.add(new ChunkBatch(List.copyOf(ids), sb.toString()));
                ids.clear();
                sb.setLength(0);
                tokens = 0;
            }
            ids.add(c.getId());
            if (!sb.isEmpty()) {
                sb.append("\n---\n");
            }
            sb.append(text);
            tokens += t;
        }
        if (!ids.isEmpty()) {
            result.add(new ChunkBatch(List.copyOf(ids), sb.toString()));
        }
        return result;
    }

    /** 容错解析 LLM 输出的 JSON（支持 ```json 代码块包裹）。 */
    GraphModels.ChunkExtraction parseExtractionJson(String raw, List<Long> chunkIds) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String json = stripCodeFence(raw);
        try {
            JsonNode root = objectMapper.readTree(json);
            List<GraphModels.EntityInput> entities = new ArrayList<>();
            JsonNode entArr = root.path("entities");
            if (entArr.isArray()) {
                for (JsonNode n : entArr) {
                    String name = n.path("name").asText("").trim();
                    if (name.isEmpty()) {
                        continue;
                    }
                    String type = n.path("type").asText("CONCEPT").trim();
                    String desc = n.path("description").asText("").trim();
                    String excerpt = n.path("excerpt").asText("").trim();
                    List<String> aliases = new ArrayList<>();
                    JsonNode aliasArr = n.path("aliases");
                    if (aliasArr.isArray()) {
                        for (JsonNode a : aliasArr) {
                            String av = a.asText("").trim();
                            if (!av.isEmpty()) {
                                aliases.add(av);
                            }
                        }
                    }
                    entities.add(new GraphModels.EntityInput(name, type, desc, aliases, excerpt));
                }
            }

            List<GraphModels.RelationInput> relations = new ArrayList<>();
            JsonNode relArr = root.path("relations");
            if (relArr.isArray()) {
                for (JsonNode n : relArr) {
                    String src = n.path("source").asText("").trim();
                    String tgt = n.path("target").asText("").trim();
                    String rel = n.path("relation").asText("").trim();
                    if (src.isEmpty() || tgt.isEmpty() || rel.isEmpty()) {
                        continue;
                    }
                    String desc = n.path("description").asText("").trim();
                    double weight = n.path("weight").asDouble(1.0);
                    relations.add(new GraphModels.RelationInput(src, tgt, rel, desc, weight));
                }
            }
            return new GraphModels.ChunkExtraction(chunkIds, entities, relations);
        } catch (Exception e) {
            log.warn("图谱 JSON 解析失败: {} | 原始片段: {}", e.getMessage(),
                    json.length() > 160 ? json.substring(0, 160) : json);
            throw new IllegalArgumentException("图谱 JSON 解析失败: " + e.getMessage(), e);
        }
    }

    private String stripCodeFence(String raw) {
        String s = raw.trim();
        if (s.startsWith("```")) {
            int firstNl = s.indexOf('\n');
            if (firstNl > 0) {
                s = s.substring(firstNl + 1);
            }
            int lastFence = s.lastIndexOf("```");
            if (lastFence >= 0) {
                s = s.substring(0, lastFence);
            }
            s = s.trim();
        }
        int start = s.indexOf('{');
        int end = s.lastIndexOf('}');
        if (start >= 0 && end > start) {
            return s.substring(start, end + 1);
        }
        return s;
    }

    private List<String> parseEntityTypes(String rawJson) {
        if (rawJson == null || rawJson.isBlank()) {
            return DEFAULT_ENTITY_TYPES;
        }
        try {
            List<String> list = objectMapper.readValue(rawJson, new TypeReference<>() {});
            List<String> clean = list.stream().map(String::trim).filter(s -> !s.isEmpty()).toList();
            return clean.isEmpty() ? DEFAULT_ENTITY_TYPES : clean;
        } catch (Exception e) {
            return DEFAULT_ENTITY_TYPES;
        }
    }

    private String buildSystemPrompt(List<String> entityTypes) {
        return """
                你是专业的知识图谱信息抽取专家。请从给定文档片段中抽取关键实体和实体间的明确关系。
                实体类型优先限定在：%s（若确有其他重要类型可使用简短中文名词）。
                要求：
                1. 只抽取文中明确提及的事实，禁止编造；
                2. 每批最多输出 8 个实体、8 条关系，只保留最重要、最具代表性的；不要抽取文档名、章节名等泛化概念；
                3. 实体名保持规范简洁，如有简称/英文名放入 aliases，aliases 最多 3 个；
                4. description 不超过 40 字，excerpt 不超过 30 字，关系 description 不超过 30 字；
                5. 关系词（relation）简洁明确（如：依赖、属于、负责、包含、部署于、调用、产生）；
                6. 严格输出单个合法 JSON 对象，使用紧凑格式（不要缩进和多余换行），不要包含额外解释文字：
                {"entities":[{"name":"实体名","type":"类型","description":"简短描述","aliases":["别名"],"excerpt":"原文短句"}],"relations":[{"source":"起点实体名","target":"终点实体名","relation":"关系词","description":"简短说明","weight":1.0}]}
                """.formatted(String.join("、", entityTypes));
    }

    private void checkStop(long docId) {
        DocumentEntity cur = documentMapper.selectStopRequestedById(docId);
        if (cur != null && cur.getStopRequested() != null && cur.getStopRequested() == 1) {
            throw new StoppedException(docId);
        }
    }

    record ChunkBatch(List<Long> chunkIds, String text) {
    }
}
