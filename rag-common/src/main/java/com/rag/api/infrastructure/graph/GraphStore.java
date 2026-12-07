package com.rag.api.infrastructure.graph;

import java.util.List;

/**
 * 知识图谱存储抽象接口（Phase 1 默认实现为 Neo4jGraphStore）。
 * 所有方法均强制传入 tenantId 与 kbId 保证多租户隔离。
 */
public interface GraphStore {

    /** 图数据库当前是否可用（不可用时检索静默降级）。 */
    boolean isAvailable();

    /** 批量幂等写入单文档抽取的实体、关系与切片证据。 */
    void upsertDocumentGraph(String tenantId, long kbId, long documentId,
                             List<GraphModels.ChunkExtraction> batches);

    /** 删除指定文档关联的图谱证据，并回收无证据支撑的 AUTO 孤儿关系与实体（保留 MANUAL）。 */
    void deleteByDocument(String tenantId, long kbId, long documentId);

    /** 删除指定切片关联的图谱证据，并回收孤儿 AUTO 节点/边。 */
    void deleteByChunk(String tenantId, long kbId, long chunkId);

    /** 清空指定知识库的全部图谱节点与关系。 */
    void deleteByKb(String tenantId, long kbId);

    /** 问答检索：种子实体匹配 → 1~maxHops 跳子图扩展 → 返回子图及排序后的关联 chunkId 列表。 */
    GraphModels.SubgraphResult querySubgraphForRetrieval(String tenantId, long kbId,
                                                         List<String> seedNames,
                                                         int seedTopN, int maxHops, int maxTriples);

    /** 加载知识库高频实体名与别名（供规则兜底实体识别与缓存）。 */
    List<String> loadTopEntityTerms(String tenantId, long kbId, int limit);

    /** 统计知识库图谱实体数与关系数。 */
    GraphModels.GraphStats stats(String tenantId, long kbId);

    /** 控制台图谱浏览：支持按关键词、类型或中心节点下钻，limit 上限 200。 */
    GraphModels.SubgraphResult browseGraph(String tenantId, long kbId, String keyword,
                                           String entityType, String centerUid,
                                           int depth, int limit);

    /** 控制台实体分页列表。 */
    GraphModels.EntityPage listEntities(String tenantId, long kbId, String keyword,
                                        String entityType, int page, int size);

    /** 查询指定实体的证据切片引用列表。 */
    List<GraphModels.GraphEvidence> listEntityEvidences(String tenantId, long kbId, String entityUid);

    /** 人工新增实体（source = MANUAL）。 */
    GraphModels.GraphEntity upsertManualEntity(String tenantId, long kbId, String name,
                                               String entityType, String description,
                                               List<String> aliases);

    /** 人工编辑实体（自动置 source = MANUAL）。 */
    GraphModels.GraphEntity updateManualEntity(String tenantId, long kbId, String uid, String name,
                                               String entityType, String description,
                                               List<String> aliases);

    /** 删除实体及其关联边与证据。 */
    boolean deleteEntity(String tenantId, long kbId, String uid);

    /** 人工新增或更新实体间关系（source = MANUAL）。 */
    GraphModels.GraphRelation upsertManualRelation(String tenantId, long kbId, String sourceUid,
                                                   String targetUid, String relationType,
                                                   String description, double weight);

    /** 删除关系边。 */
    boolean deleteRelation(String tenantId, long kbId, String uid);
}
