-- 知识图谱（GraphRAG / Neo4j）元数据开关与状态字段：
-- 图谱节点/边/证据存放在 Neo4j；MySQL 仅维护知识库开关、实体类型白名单与文档抽取状态；
-- 复用 V28 index_cleanup_task（target 扩展支持 NEO4J）保证文档删除补偿最终一致。

ALTER TABLE knowledge_base
    ADD COLUMN kg_enabled      TINYINT      NOT NULL DEFAULT 0 COMMENT '是否启用知识图谱：0关闭 1开启' AFTER index_target_version,
    ADD COLUMN kg_entity_types VARCHAR(512) DEFAULT NULL COMMENT '自定义实体类型JSON数组，空则用默认类型' AFTER kg_enabled,
    ADD COLUMN kg_status       VARCHAR(16)  NOT NULL DEFAULT 'IDLE' COMMENT '知识库图谱状态：IDLE/BUILDING/READY/FAILED' AFTER kg_entity_types;

ALTER TABLE document
    ADD COLUMN kg_status VARCHAR(16)  NOT NULL DEFAULT 'NONE' COMMENT '文档图谱抽取状态：NONE/PENDING/EXTRACTING/READY/FAILED/SKIPPED' AFTER stop_requested,
    ADD COLUMN kg_error  VARCHAR(512) DEFAULT NULL COMMENT '文档图谱抽取最近一次失败原因' AFTER kg_status;
