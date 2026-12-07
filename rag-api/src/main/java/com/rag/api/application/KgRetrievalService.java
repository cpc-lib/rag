package com.rag.api.application;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rag.api.infrastructure.etcd.EtcdService;
import com.rag.api.infrastructure.graph.EntityNormalizer;
import com.rag.api.infrastructure.graph.GraphModels;
import com.rag.api.infrastructure.graph.GraphStore;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 知识图谱增强检索服务：
 * - 结合 QueryRewrite 提取的实体与知识库高频实体词典（Redis 5 分钟缓存）定位种子实体；
 * - 调用 Neo4j 1~2 跳子图扩展，返回关联 chunkId（参与 RRF 融合）与结构化三元组文本；
 * - Neo4j 不可达或查询异常时静默降级，不阻断主检索。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class KgRetrievalService {

    private static final String DICT_KEY_PREFIX = "rag:kg:dict:";
    private static final Duration DICT_TTL = Duration.ofMinutes(5);

    public record KgOutcome(boolean available, List<GraphModels.GraphEntity> nodes,
                            List<GraphModels.GraphRelation> edges, List<Long> chunkIds,
                            String graphContext) {
        public static KgOutcome unavailable() {
            return new KgOutcome(false, List.of(), List.of(), List.of(), "");
        }

        public static KgOutcome emptyAvailable() {
            return new KgOutcome(true, List.of(), List.of(), List.of(), "");
        }
    }

    private final GraphStore graphStore;
    private final StringRedisTemplate redis;
    private final ObjectMapper objectMapper;

    public KgOutcome retrieve(String tenantId, long kbId, String question,
                              List<String> llmEntities, EtcdService.RetrievalConfig rc) {
        if (!graphStore.isAvailable()) {
            return KgOutcome.unavailable();
        }
        long start = System.currentTimeMillis();
        try {
            Set<String> seeds = new LinkedHashSet<>();
            if (llmEntities != null) {
                for (String e : llmEntities) {
                    if (e != null && !e.isBlank()) {
                        seeds.add(e.trim());
                    }
                }
            }
            // 规则兜底：用知识库高频实体词典对原问题做子串匹配（长词优先）
            List<String> dictMatches = matchDictionary(tenantId, kbId, question, rc.kgSeedTopN);
            seeds.addAll(dictMatches);
            if (seeds.isEmpty()) {
                return KgOutcome.emptyAvailable();
            }

            GraphModels.SubgraphResult sub = graphStore.querySubgraphForRetrieval(
                    tenantId, kbId, new ArrayList<>(seeds),
                    rc.kgSeedTopN, rc.kgMaxHops, rc.kgMaxTriples);
            if (sub.nodes().isEmpty() && sub.edges().isEmpty()) {
                return KgOutcome.emptyAvailable();
            }

            String graphContext = formatGraphContext(sub, rc.kgMaxTokens);
            log.info("知识图谱检索完成 kb={} seeds={} nodes={} edges={} chunks={} 耗时={}ms",
                    kbId, seeds.size(), sub.nodes().size(), sub.edges().size(),
                    sub.rankedChunkIds().size(), System.currentTimeMillis() - start);
            return new KgOutcome(true, sub.nodes(), sub.edges(), sub.rankedChunkIds(), graphContext);
        } catch (Exception e) {
            log.warn("知识图谱检索失败（静默降级为向量+关键词检索）kb={} 耗时={}ms: {}",
                    kbId, System.currentTimeMillis() - start, e.getMessage());
            return KgOutcome.unavailable();
        }
    }

    /** 清理指定知识库的实体词典缓存（图谱重建/增删实体时调用）。 */
    public void evictDictCache(String tenantId, long kbId) {
        if (redis == null) {
            return;
        }
        try {
            redis.delete(DICT_KEY_PREFIX + tenantId + ":" + kbId);
        } catch (Exception ignored) {
        }
    }

    private List<String> matchDictionary(String tenantId, long kbId, String question, int limit) {
        if (question == null || question.isBlank()) {
            return List.of();
        }
        String normQ = EntityNormalizer.normalize(question);
        if (normQ.isEmpty()) {
            return List.of();
        }
        List<String> terms = loadCachedTerms(tenantId, kbId);
        if (terms.isEmpty()) {
            return List.of();
        }
        List<String> sorted = terms.stream()
                .sorted(Comparator.comparingInt(String::length).reversed())
                .toList();
        List<String> matched = new ArrayList<>();
        for (String term : sorted) {
            String normTerm = EntityNormalizer.normalize(term);
            if (normTerm.length() >= 2 && normQ.contains(normTerm)) {
                matched.add(term);
                if (matched.size() >= Math.max(3, limit)) {
                    break;
                }
            }
        }
        return matched;
    }

    private List<String> loadCachedTerms(String tenantId, long kbId) {
        String key = DICT_KEY_PREFIX + tenantId + ":" + kbId;
        if (redis != null) {
            try {
                String cached = redis.opsForValue().get(key);
                if (cached != null) {
                    return objectMapper.readValue(cached, new TypeReference<>() {});
                }
            } catch (Exception ignored) {
            }
        }
        List<String> terms = graphStore.loadTopEntityTerms(tenantId, kbId, 500);
        if (redis != null) {
            try {
                redis.opsForValue().set(key, objectMapper.writeValueAsString(terms), DICT_TTL);
            } catch (Exception ignored) {
            }
        }
        return terms;
    }

    static String formatGraphContext(GraphModels.SubgraphResult sub, int maxTokens) {
        if (sub.edges().isEmpty() && sub.nodes().isEmpty()) {
            return "";
        }
        int budget = Math.max(200, maxTokens);
        StringBuilder sb = new StringBuilder("【知识图谱关联】\n");
        int used = estimateTokens(sb.toString());

        for (GraphModels.GraphRelation edge : sub.edges()) {
            StringBuilder line = new StringBuilder("- ")
                    .append(edge.sourceName())
                    .append(" --(").append(edge.relationType()).append(")--> ")
                    .append(edge.targetName());
            if (edge.description() != null && !edge.description().isBlank()) {
                line.append("：").append(edge.description().trim());
            }
            line.append('\n');
            int t = estimateTokens(line.toString());
            if (used + t > budget) {
                break;
            }
            sb.append(line);
            used += t;
        }
        if (sub.edges().isEmpty()) {
            for (GraphModels.GraphEntity node : sub.nodes()) {
                if (node.description() == null || node.description().isBlank()) {
                    continue;
                }
                String line = "- [" + node.entityType() + "] " + node.name() + "：" + node.description().trim() + "\n";
                int t = estimateTokens(line);
                if (used + t > budget) {
                    break;
                }
                sb.append(line);
                used += t;
            }
        }
        return sb.length() <= "【知识图谱关联】\n".length() ? "" : sb.toString().trim();
    }

    private static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        int tokens = 0;
        int ascii = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < 128 && Character.isLetterOrDigit(c)) {
                ascii++;
            } else {
                if (ascii > 0) {
                    tokens += (ascii + 3) / 4;
                    ascii = 0;
                }
                if (!Character.isWhitespace(c)) {
                    tokens++;
                }
            }
        }
        if (ascii > 0) {
            tokens += (ascii + 3) / 4;
        }
        return tokens;
    }
}
