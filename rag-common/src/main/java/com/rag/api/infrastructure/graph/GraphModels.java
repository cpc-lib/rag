package com.rag.api.infrastructure.graph;

import java.util.List;

/**
 * 知识图谱共享领域模型（api 与 worker 共用）。
 */
public final class GraphModels {

    private GraphModels() {
    }

    public record EntityInput(String name, String entityType, String description,
                              List<String> aliases, String excerpt) {
    }

    public record RelationInput(String sourceName, String targetName, String relationType,
                                String description, double weight) {
    }

    public record ChunkExtraction(List<Long> chunkIds, List<EntityInput> entities,
                                  List<RelationInput> relations) {
    }

    public record GraphEntity(String uid, String name, String normalizedName, String entityType,
                              String description, List<String> aliases, String source,
                              int mentionCount) {
    }

    public record GraphRelation(String uid, String sourceUid, String sourceName,
                                String targetUid, String targetName, String relationType,
                                String description, double weight, String source,
                                List<Long> docIds, List<Long> chunkIds) {
    }

    public record GraphEvidence(long documentId, long chunkId, String excerpt) {
    }

    public record SubgraphResult(List<GraphEntity> nodes, List<GraphRelation> edges,
                                 List<Long> rankedChunkIds) {
        public static SubgraphResult empty() {
            return new SubgraphResult(List.of(), List.of(), List.of());
        }
    }

    public record EntityPage(List<GraphEntity> records, long total) {
    }

    public record GraphStats(long entityCount, long relationCount, boolean available) {
    }
}
