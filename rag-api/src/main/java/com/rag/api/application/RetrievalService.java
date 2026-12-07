package com.rag.api.application;

import com.rag.api.common.BizException;
import com.rag.api.common.ErrorCode;
import com.rag.api.common.TenantContext;
import com.rag.api.infrastructure.etcd.EtcdService;
import com.rag.api.infrastructure.graph.GraphModels;
import com.rag.api.infrastructure.llm.LlmClient;
import com.rag.api.infrastructure.llm.RerankClient;
import com.rag.api.infrastructure.persistence.entity.ChunkEntity;
import com.rag.api.infrastructure.persistence.entity.DocumentEntity;
import com.rag.api.infrastructure.persistence.entity.KnowledgeBaseEntity;
import com.rag.api.infrastructure.persistence.entity.ModelEntity;
import com.rag.api.infrastructure.persistence.mapper.ChunkMapper;
import com.rag.api.infrastructure.persistence.mapper.DocumentMapper;
import com.rag.api.infrastructure.persistence.mapper.KnowledgeBaseMapper;
import com.rag.api.infrastructure.search.EsSearchClient;
import com.rag.api.infrastructure.search.MilvusClientWrapper;
import com.rag.api.infrastructure.storage.ObjectStorage;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 混合检索（spec 4.2）：Milvus 余弦 + ES BM25 双路召回 → RRF(k) 融合 → Top-K。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RetrievalService {

    public record Citation(int seq, long chunkId, Long parentChunkId, long documentId,
                           String documentName, int page, String sectionPath, String contentType,
                           String previewUrl, String content, String bbox, String sourceId,
                           String blockType, String imageUrl) {
        public String material() {
            StringBuilder sb = new StringBuilder("[").append(seq).append("] （")
                    .append(documentName).append(" 第").append(page + 1).append("页");
            if (sectionPath != null && !sectionPath.isBlank()) {
                sb.append(" · 章节：").append(sectionPath);
            }
            if (imageUrl != null) {
                sb.append(" · 图片");
            }
            return sb.append("）\n").append(content).toString();
        }
    }

    /** vectorAvailable / keywordAvailable 表示各召回通道本次是否真正执行成功，用于降级观测。 */
    public record RetrievalResult(List<Citation> citations, double bestVectorScore,
                                  boolean vectorAvailable, boolean keywordAvailable,
                                  boolean graphAvailable, List<GraphModels.GraphEntity> graphNodes,
                                  List<GraphModels.GraphRelation> graphEdges, String graphContext) {
        public RetrievalResult(List<Citation> citations, double bestVectorScore,
                               boolean vectorAvailable, boolean keywordAvailable) {
            this(citations, bestVectorScore, vectorAvailable, keywordAvailable,
                    false, List.of(), List.of(), "");
        }
        public boolean degraded() {
            return !vectorAvailable || !keywordAvailable;
        }
    }

    private final KnowledgeBaseMapper kbMapper;
    private final ModelService modelService;
    private final ChunkMapper chunkMapper;
    private final DocumentMapper documentMapper;
    private final LlmClient llmClient;
    private final RerankClient rerankClient;
    private final MilvusClientWrapper milvus;
    private final EsSearchClient es;
    private final ObjectStorage minio;
    private final EtcdService etcdService;
    private final MeterRegistry meterRegistry;
    private final KgRetrievalService kgRetrievalService;

    public RetrievalResult retrieve(TenantContext.Session session, long kbId, String question) {
        return retrieve(session, kbId, question, List.of());
    }

    /**
     * 多 Query 检索（RAG-013）：原问题 + 改写/扩展 Query 分别召回，
     * 所有通道结果按 RRF 统一融合、去重后再进入 Rerank 与上下文预算。
     */
    public RetrievalResult retrieve(TenantContext.Session session, long kbId, String question,
                                    List<String> extraQueries) {
        return retrieve(session, kbId, question, extraQueries, List.of());
    }

    public RetrievalResult retrieve(TenantContext.Session session, long kbId, String question,
                                    List<String> extraQueries, List<String> queryEntities) {
        long retrievalStart = System.currentTimeMillis();
        KnowledgeBaseEntity kb = kbMapper.selectById(kbId);
        if (kb == null) {
            throw BizException.notFound("知识库不存在");
        }
        // 跨租户统一返回"不存在"，不泄露资源存在性（AGENTS §8.3 / RAG-010）
        if (!session.isPlatformAdmin() && !kb.getTenantId().equals(session.tenantId())) {
            throw BizException.notFound("知识库不存在");
        }
        EtcdService.RetrievalConfig rc = etcdService.retrievalConfig();

        // 检索 Query 集合：原问题始终保留，改写结果去重追加
        List<String> queries = new ArrayList<>();
        queries.add(question);
        if (extraQueries != null) {
            for (String q : extraQueries) {
                if (q != null && !q.isBlank() && !queries.contains(q)) {
                    queries.add(q);
                }
            }
        }

        // 读名称统一走别名（重建切换对检索透明）；别名不存在时回退逻辑基名（兼容历史索引）
        String milvusReadName = milvus.resolveReadName(kb.getMilvusCollection());
        String esReadName = es.resolveReadName(kb.getEsIndex());

        // 1. 向量通道：Query Embedding + Milvus。逐 Query 独立降级，全部失败才关闭通道。
        boolean vectorAvailable = true;
        List<MilvusClientWrapper.MilvusHit> vectorHits = new ArrayList<>();
        List<List<Long>> vectorLists = new ArrayList<>();
        ModelEntity emb = modelService.findEnabled(kb.getTenantId(), ModelService.EMBEDDING);
        if (emb == null || emb.getModel() == null) {
            vectorAvailable = false;
            log.warn("向量通道不可用（租户未启用向量模型）kb={} tenant={}", kbId, kb.getTenantId());
        } else {
            int vectorOk = 0;
            for (int i = 0; i < queries.size(); i++) {
                long vecStart = System.currentTimeMillis();
                try {
                    float[] vector = llmClient.embed(emb.getBaseUrl(), emb.getApiKey(),
                            emb.getModel(), List.of(queries.get(i))).get(0);
                    List<MilvusClientWrapper.MilvusHit> hits =
                            milvus.search(milvusReadName, vector, rc.vectorTopN);
                    vectorHits.addAll(hits);
                    vectorLists.add(hits.stream().map(MilvusClientWrapper.MilvusHit::chunkId).toList());
                    vectorOk++;
                    log.info("向量检索（Milvus）kb={} query#={} collection={} topN={} 命中={}条 耗时={}ms",
                            kbId, i, milvusReadName, rc.vectorTopN, hits.size(),
                            System.currentTimeMillis() - vecStart);
                } catch (Exception e) {
                    log.warn("向量检索失败 kb={} query#={} collection={} 耗时={}ms: {}",
                            kbId, i, milvusReadName,
                            System.currentTimeMillis() - vecStart, e.getMessage());
                }
            }
            if (vectorOk == 0) {
                vectorAvailable = false;
                log.warn("向量通道全部 Query 检索失败，降级为仅关键词检索 kb={}", kbId);
            }
        }

        // 2. 关键词通道：ES BM25。逐 Query 独立降级，全部失败才关闭通道。
        boolean keywordAvailable = true;
        List<List<Long>> keywordLists = new ArrayList<>();
        int keywordOk = 0;
        for (int i = 0; i < queries.size(); i++) {
            long kwStart = System.currentTimeMillis();
            try {
                List<Long> ids = es.search(esReadName, queries.get(i), rc.keywordTopN);
                keywordLists.add(ids);
                keywordOk++;
                log.info("关键词检索（ES BM25）kb={} query#={} index={} topN={} 命中={}条 耗时={}ms",
                        kbId, i, esReadName, rc.keywordTopN, ids.size(),
                        System.currentTimeMillis() - kwStart);
            } catch (Exception e) {
                log.warn("关键词检索失败 kb={} query#={} index={} 耗时={}ms: {}",
                        kbId, i, esReadName, System.currentTimeMillis() - kwStart, e.getMessage());
            }
        }
        if (keywordOk == 0) {
            keywordAvailable = false;
            log.warn("关键词通道全部 Query 检索失败，保留向量结果 kb={}", kbId);
        }
        // 双通道均不可用属于基础设施故障，必须显式报错，不能伪装成"知识库无匹配"
        if (!vectorAvailable && !keywordAvailable) {
            meterRegistry.counter("rag.retrieval.channel_unavailable", "channel", "all").increment();
            throw new BizException(ErrorCode.UPSTREAM,
                    "向量检索与关键词检索均不可用，请检查向量模型与 Elasticsearch 配置");
        }
        if (!vectorAvailable) {
            meterRegistry.counter("rag.retrieval.channel_unavailable", "channel", "vector").increment();
        }
        if (!keywordAvailable) {
            meterRegistry.counter("rag.retrieval.channel_unavailable", "channel", "keyword").increment();
        }
        double bestScore = vectorHits.stream().mapToDouble(MilvusClientWrapper.MilvusHit::score)
                .max().orElse(0.0);

        // 3. RRF 融合（每个 Query 的每个通道各算一路）→ candidateTopK → 可选 Rerank → topK
        List<Long> vectorIds = distinct(vectorLists);
        List<Long> keywordIds = distinct(keywordLists);
        List<List<Long>> rankedLists = new ArrayList<>(vectorLists);
        rankedLists.addAll(keywordLists);
        // 2.5 知识图谱通道（仅当知识库开启 kg_enabled=1 时激活，失败静默降级）
        KgRetrievalService.KgOutcome kgOutcome = (kb.getKgEnabled() != null && kb.getKgEnabled() == 1
                && kgRetrievalService != null)
                ? kgRetrievalService.retrieve(kb.getTenantId(), kbId, question, queryEntities, rc)
                : KgRetrievalService.KgOutcome.unavailable();
        if (!kgOutcome.chunkIds().isEmpty()) {
            rankedLists.add(kgOutcome.chunkIds());
        }
        Map<Long, Double> rrf = rrfScores(rankedLists, rc.rrfK);
        Set<Long> vectorIdSet = new HashSet<>(vectorIds);
        long overlap = keywordIds.stream().filter(vectorIdSet::contains).count();
        meterRegistry.counter("rag.retrieval.channel_overlap", "overlap", overlap > 0 ? "yes" : "no")
                .increment();
        int candidateLimit = Math.max(rc.topK, rc.candidateTopK);
        List<Long> candidateIds = rrfFuse(rankedLists, rc.rrfK, candidateLimit);
        log.info("RRF 融合 kb={} queries={} rrfK={} 向量={}条 关键词={}条 双路重叠={}条 融合去重={}条 候选={}条 vectorAvailable={} keywordAvailable={}",
                kbId, queries.size(), rc.rrfK, vectorIds.size(), keywordIds.size(), overlap, rrf.size(),
                candidateIds.size(), vectorAvailable, keywordAvailable);
        // 多轮改写后 Rerank 优先使用独立改写的主 Query，避免指代型原问题打分失真
        String rerankQuery = (extraQueries != null && !extraQueries.isEmpty()
                && extraQueries.get(0) != null && !extraQueries.get(0).isBlank())
                ? extraQueries.get(0).trim()
                : question;
        List<Long> topIds = rerankIfEnabled(kb, rerankQuery, candidateIds, rc.topK);
        log.info("检索最终排序 kb={} topK={} ids={}", kbId, topIds.size(), topIds);

        // 4. child → parent 扩展：同 parent 去重（保留最高排名），parent 内容作为引用上下文
        Map<Long, ChunkEntity> chunks = topIds.isEmpty() ? Map.of()
                : chunkMapper.selectByIds(kb.getTenantId(), topIds).stream()
                .filter(c -> !"DELETED".equals(c.getStatus()))
                // 索引可能残留其他知识库/租户的 chunk id，必须按本次检索的 KB 归属过滤（RAG-010）
                .filter(c -> kb.getId().equals(c.getKbId()) && kb.getTenantId().equals(c.getTenantId()))
                .collect(Collectors.toMap(ChunkEntity::getId, Function.identity(), (a, b) -> a));
        Set<Long> needLoad = new HashSet<>(chunks.keySet());
        chunks.values().forEach(c -> {
            if (c.getParentChunkId() != null) {
                needLoad.add(c.getParentChunkId());
            }
        });
        Map<Long, ChunkEntity> all = needLoad.equals(chunks.keySet()) ? chunks
                : chunkMapper.selectByIds(kb.getTenantId(), needLoad).stream()
                .filter(c -> kb.getId().equals(c.getKbId()) && kb.getTenantId().equals(c.getTenantId()))
                .collect(Collectors.toMap(ChunkEntity::getId, Function.identity(), (a, b) -> a));

        Set<Long> docIds = new HashSet<>();
        Set<Long> emittedUnits = new HashSet<>();
        for (Long id : topIds) {
            ChunkEntity child = chunks.get(id);
            if (child == null) {
                continue;
            }
            long unitKey = child.getParentChunkId() == null ? id : child.getParentChunkId();
            if (!emittedUnits.add(unitKey)) {
                continue;
            }
            ChunkEntity unit = all.get(unitKey);
            docIds.add((unit != null ? unit : child).getDocumentId());
        }
        Map<Long, DocumentEntity> docs = docIds.isEmpty() ? Map.of()
                : documentMapper.selectByIds(kb.getTenantId(), docIds).stream()
                // 引用与预签名 URL 只允许来自当前知识库/租户的文档
                .filter(d -> kb.getId().equals(d.getKbId()) && kb.getTenantId().equals(d.getTenantId()))
                .filter(d -> d.getStatus() == null || "READY".equals(d.getStatus()))
                .collect(Collectors.toMap(DocumentEntity::getId, Function.identity()));

        int graphTokens = kgOutcome.graphContext().isBlank() ? 0 : countTokens(kgOutcome.graphContext());
        int chunkTokenBudget = Math.max(2000, rc.maxContextTokens - graphTokens);
        List<Citation> citations = new ArrayList<>();
        int seq = 1;
        int usedTokens = 0;
        Set<Long> citedUnits = new HashSet<>();
        for (Long id : topIds) {
            if (citations.size() >= rc.finalContextTopK || usedTokens >= chunkTokenBudget) {
                break;
            }
            ChunkEntity child = chunks.get(id);
            if (child == null) {
                continue;
            }
            long unitKey = child.getParentChunkId() == null ? id : child.getParentChunkId();
            ChunkEntity unit = all.get(unitKey);
            if (unit == null || "DELETED".equals(unit.getStatus())
                    || !unit.getDocumentId().equals(child.getDocumentId())) {
                unit = child; // parent 缺失或跨文档时回退 child 自身
            }
            // 失效 parent 的 children 仍是独立检索单元，不能用旧 parentId 合并。
            unitKey = unit.getId();
            if (citedUnits.contains(unitKey)) {
                continue;
            }
            DocumentEntity doc = docs.get(unit.getDocumentId());
            if (doc == null) {
                // 已删除或未就绪文档的残留切片不进入引用和 Prompt
                continue;
            }
            String sectionPath = child.getSectionPath();
            if (sectionPath == null || sectionPath.isBlank()) {
                sectionPath = child.getSectionTitle();
            }
            if (sectionPath == null || sectionPath.isBlank()) {
                sectionPath = unit.getSectionPath();
            }
            String unitContent = unit.getContent() == null ? "" : unit.getContent();
            String childContent = child.getContent() == null ? "" : child.getContent();
            Citation citation = new Citation(seq, id,
                    unit.getId().equals(child.getId()) ? null : unit.getId(), unit.getDocumentId(),
                    doc.getFileName() == null ? "" : doc.getFileName(),
                    child.getPage() == null ? 0 : child.getPage(), sectionPath, child.getContentType(),
                    minio.presignUrl(doc.getObjectKey()),
                    unitContent, child.getBbox(), child.getSourceId(), child.getBlockType(),
                    imageUrl(child));
            int remaining = chunkTokenBudget - usedTokens;
            if (countTokens(citation.material()) > remaining && unit != child) {
                citation = new Citation(seq, id, null, child.getDocumentId(), citation.documentName(),
                        citation.page(), sectionPath, child.getContentType(), citation.previewUrl(),
                        childContent, citation.bbox(), citation.sourceId(), child.getBlockType(),
                        citation.imageUrl());
                unitKey = child.getId();
            }
            if (countTokens(citation.material()) > remaining) {
                int contentBudget = remaining - countTokens(citation.material().substring(0,
                        citation.material().length() - citation.content().length()));
                if (contentBudget <= 0) {
                    continue;
                }
                String bounded = truncateToTokens(citation.content(), contentBudget);
                citation = new Citation(seq, id, citation.parentChunkId(), citation.documentId(),
                        citation.documentName(), citation.page(), citation.sectionPath(),
                        citation.contentType(), citation.previewUrl(), bounded,
                        citation.bbox(), citation.sourceId(), citation.blockType(), citation.imageUrl());
            }
            int citationTokens = countTokens(citation.material());
            if (citation.content().isBlank() || citationTokens > remaining) {
                continue;
            }
            citations.add(citation);
            citedUnits.add(unitKey);
            usedTokens += citationTokens;
            seq++;
        }
        RetrievalResult result = new RetrievalResult(citations, bestScore, vectorAvailable, keywordAvailable, kgOutcome.available(), kgOutcome.nodes(), kgOutcome.edges(), kgOutcome.graphContext());
        recordMetrics(result, System.currentTimeMillis() - retrievalStart);
        return result;
    }

    /** 与 worker embeddingText 对齐：文档名 + 章节 + 类型 + 正文，避免精排输入与向量化输入语义错位。 */
    private static String rerankText(ChunkEntity chunk, Map<Long, String> docNames) {
        StringBuilder sb = new StringBuilder();
        String name = docNames.get(chunk.getDocumentId());
        if (name != null && !name.isBlank()) {
            sb.append("文档：").append(name).append('\n');
        }
        if (chunk.getSectionPath() != null && !chunk.getSectionPath().isBlank()) {
            sb.append("章节：").append(chunk.getSectionPath()).append('\n');
        }
        sb.append("类型：").append(chunk.getContentType() == null ? "TEXT" : chunk.getContentType())
                .append("\n\n");
        return sb.append(chunk.getContent()).toString();
    }

    /** IMAGE 切片返回稳定的图片访问路径（走接口鉴权，避免预签名 URL 过期导致历史会话缺图）。 */
    private static String imageUrl(ChunkEntity chunk) {
        if (!"IMAGE".equals(chunk.getContentType())
                || chunk.getImageKey() == null || chunk.getImageKey().isBlank()) {
            return null;
        }
        return "/api/v1/chunks/" + chunk.getId() + "/image";
    }

    /** 多路结果按首次出现顺序去重合并。 */
    private static List<Long> distinct(List<List<Long>> lists) {
        Set<Long> merged = new LinkedHashSet<>();
        for (List<Long> ids : lists) {
            merged.addAll(ids);
        }
        return new ArrayList<>(merged);
    }

    /**
     * RRF 融合分数：score = Σ 1/(k + rank)。LinkedHashMap 保序，
     * 分数相同时按首次出现顺序，保证检索与离线评测结果可复现。
     */
    static Map<Long, Double> rrfScores(List<Long> vectorIds, List<Long> keywordIds, int rrfK) {
        return rrfScores(List.of(vectorIds, keywordIds), rrfK);
    }

    /** 多路 RRF：每一路（Query × 通道）独立按名次贡献 1/(k+rank)。 */
    static Map<Long, Double> rrfScores(List<List<Long>> rankedLists, int rrfK) {
        Map<Long, Double> scores = new LinkedHashMap<>();
        for (List<Long> ids : rankedLists) {
            for (int i = 0; i < ids.size(); i++) {
                scores.merge(ids.get(i), 1.0 / (rrfK + i + 1), Double::sum);
            }
        }
        return scores;
    }

    /** RRF 排序（稳定排序，同分保持向量通道优先的首次出现顺序），检索与离线评测共用。 */
    public static List<Long> rrfFuse(List<Long> vectorIds, List<Long> keywordIds, int rrfK, int limit) {
        return rrfFuse(List.of(vectorIds, keywordIds), rrfK, limit);
    }

    public static List<Long> rrfFuse(List<List<Long>> rankedLists, int rrfK, int limit) {
        List<Map.Entry<Long, Double>> entries = new ArrayList<>(
                rrfScores(rankedLists, rrfK).entrySet());
        entries.sort(Map.Entry.<Long, Double>comparingByValue().reversed());
        return entries.stream().limit(Math.max(0, limit)).map(Map.Entry::getKey).toList();
    }

    /** 检索指标（ISSUE RAG-004/RAG-011）：延迟、降级率、空召回率，通过 /actuator/metrics 暴露。 */
    private void recordMetrics(RetrievalResult result, long costMs) {
        String degraded = Boolean.toString(result.degraded());
        meterRegistry.timer("rag.retrieval.duration", "degraded", degraded)
                .record(Duration.ofMillis(Math.max(0, costMs)));
        meterRegistry.counter("rag.retrieval.total", "degraded", degraded).increment();
        if (result.citations().isEmpty()) {
            meterRegistry.counter("rag.retrieval.empty", "degraded", degraded).increment();
        }
    }

    /**
     * 可选二阶段精排：租户启用 RERANK 模型时，对 RRF 候选做 query + child chunk 精排。
     * 模型未配置、返回空、超时或任意异常均静默降级为 RRF 原排序，不阻断问答主链路。
     */
    private List<Long> rerankIfEnabled(KnowledgeBaseEntity kb, String question,
                                       List<Long> candidateIds, int topK) {
        List<Long> rrfOrdered = candidateIds.stream().limit(topK).toList();
        if (candidateIds.size() <= 1) {
            return rrfOrdered;
        }
        ModelEntity rerank = modelService.findEnabled(kb.getTenantId(), ModelService.RERANK);
        if (rerank == null || rerank.getModel() == null) {
            meterRegistry.counter("rag.rerank.outcome", "outcome", "not_configured").increment();
            return rrfOrdered;
        }
        Map<Long, ChunkEntity> candidates = chunkMapper.selectByIds(kb.getTenantId(), candidateIds).stream()
                .filter(c -> !"DELETED".equals(c.getStatus()))
                .filter(c -> kb.getId().equals(c.getKbId()) && kb.getTenantId().equals(c.getTenantId()))
                .collect(Collectors.toMap(ChunkEntity::getId, Function.identity(), (a, b) -> a));
        List<Long> validIds = candidateIds.stream().filter(candidates::containsKey).toList();
        if (validIds.isEmpty()) {
            meterRegistry.counter("rag.rerank.outcome", "outcome", "no_candidate").increment();
            return List.of();
        }
        Set<Long> candidateDocIds = candidates.values().stream()
                .map(ChunkEntity::getDocumentId).filter(java.util.Objects::nonNull)
                .collect(Collectors.toSet());
        Map<Long, String> docNames = candidateDocIds.isEmpty() ? Map.of()
                : documentMapper.selectByIds(kb.getTenantId(), candidateDocIds).stream()
                .collect(Collectors.toMap(DocumentEntity::getId,
                        d -> d.getFileName() == null ? "" : d.getFileName(), (a, b) -> a));
        List<String> documents = validIds.stream()
                .map(id -> rerankText(candidates.get(id), docNames)).toList();
        try {
            long start = System.currentTimeMillis();
            List<RerankClient.RerankHit> hits = rerankClient.rerank(
                    rerank.getBaseUrl(), rerank.getApiKey(), rerank.getModel(), question, documents, topK);
            if (hits.isEmpty()) {
                meterRegistry.counter("rag.rerank.outcome", "outcome", "empty").increment();
                log.warn("Rerank 返回空结果，降级使用 RRF 排序 kb={}", kb.getId());
                return rrfOrdered;
            }
            List<Long> ordered = new ArrayList<>();
            for (RerankClient.RerankHit hit : hits) {
                if (hit.index() >= 0 && hit.index() < validIds.size()) {
                    Long id = validIds.get(hit.index());
                    if (!ordered.contains(id)) {
                        ordered.add(id);
                    }
                }
            }
            if (ordered.isEmpty()) {
                meterRegistry.counter("rag.rerank.outcome", "outcome", "invalid").increment();
                log.warn("Rerank 结果索引全部越界，降级使用 RRF 排序 kb={}", kb.getId());
                return rrfOrdered;
            }
            // 精排只返回部分候选时，按 RRF 顺序补齐，避免最终上下文数量不足
            for (Long id : validIds) {
                if (ordered.size() >= topK) {
                    break;
                }
                if (!ordered.contains(id)) {
                    ordered.add(id);
                }
            }
            List<Long> result = ordered.stream().limit(topK).toList();
            long cost = System.currentTimeMillis() - start;
            meterRegistry.counter("rag.rerank.outcome", "outcome", "applied").increment();
            meterRegistry.timer("rag.rerank.duration").record(Duration.ofMillis(cost));
            log.info("Rerank 精排完成 kb={} 候选={}条 返回={}条 耗时={}ms ids={}",
                    kb.getId(), validIds.size(), hits.size(), cost, result);
            return result;
        } catch (Exception e) {
            meterRegistry.counter("rag.rerank.outcome", "outcome", "error").increment();
            log.warn("Rerank 调用失败，降级使用 RRF 排序 kb={}: {}", kb.getId(), e.getMessage());
            return rrfOrdered;
        }
    }

    /** 与 Worker 的切片计数保持同一近似口径。 */
    static int countTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int tokens = 0;
        int asciiRun = 0;
        for (int i = 0; i < text.length();) {
            int c = text.codePointAt(i);
            i += Character.charCount(c);
            if (isAsciiAlnum(c)) {
                asciiRun++;
                continue;
            }
            if (asciiRun > 0) {
                tokens += (asciiRun + 3) / 4;
                asciiRun = 0;
            }
            if (!Character.isWhitespace(c)) {
                tokens++;
            }
        }
        return tokens + (asciiRun + 3) / 4;
    }

    private static String truncateToTokens(String text, int maxTokens) {
        int used = 0;
        int asciiRun = 0;
        int end = 0;
        for (int i = 0; i < text.length();) {
            int codePoint = text.codePointAt(i);
            int next = i + Character.charCount(codePoint);
            int cost = isAsciiAlnum(codePoint) ? (asciiRun++ % 4 == 0 ? 1 : 0)
                    : Character.isWhitespace(codePoint) ? 0 : 1;
            if (!isAsciiAlnum(codePoint)) {
                asciiRun = 0;
            }
            if (used + cost > maxTokens) {
                break;
            }
            used += cost;
            end = next;
            i = next;
        }
        return text.substring(0, end).stripTrailing();
    }

    private static boolean isAsciiAlnum(int c) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9';
    }
}
