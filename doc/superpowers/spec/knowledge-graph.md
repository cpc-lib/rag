# 知识图谱（GraphRAG）能力设计规格（Neo4j 版）

> 适用模块：`rag-common` / `rag-api` / `rag-worker` / `knowledge-console` / `docker-compose.yml`
> 基线 commit：`e882be0`（设计阶段）→ 已实施并推送：`a191acb`（功能主体）、`a521923`（抽取调优与修复）
> 关联 plan：[plan/knowledge-graph.md](../plan/knowledge-graph.md)

---

## 1. 背景与目标

当前多租户 RAG 平台已具备文档解析、15 种切片策略（Parent-Child）、Milvus 向量 + ES BM25 混合检索、RRF 融合、Query 改写、可选 Rerank 精排与 SSE 流式问答能力，但仍属于典型的**片段级（Chunk-based）检索**，在以下场景存在天然短板：

1. **跨文档多跳推理**：实体 A 在文档 1 中关联实体 B，实体 B 在文档 2 中关联实体 C，用户问 A 与 C 的关系时，单靠语义向量或关键词难以同时召回两段隐含关联的切片。
2. **全局实体关系梳理**：诸如“某项目涉及哪些核心人员与上游系统”“某产品的全部依赖链路是什么”等问题，依赖散落在多页/多文档中的结构化关系汇总。
3. **同义别名与指代对齐**：同一实体在不同文档中使用简称、英文名或别名，缺乏知识库级统一实体视图。

### 设计目标

- **原生图数据库支撑（Phase 1 引入 Neo4j 5）**：在根 `docker-compose.yml` 引入 `neo4j:5.26-community`，使用官方轻量 Bolt 驱动 `neo4j-java-driver` 直写参数化 Cypher，天然支持 1~N 跳子图遍历、最短路径与社区扩展；同时通过 `GraphStore` 接口抽象隔离存储细节。
- **严格多租户隔离与向后兼容**：知识库级开关（`kg_enabled`，默认关闭）；Neo4j 社区版单库内所有节点/边强制携带 `tenantId` + `kbId` 属性与复合索引，所有 Cypher 查询必须带租户与知识库隔离条件；未开启图谱的知识库零额外开销。
- **异步解耦与显式降级**：图谱抽取在文档 `READY` 之后异步执行，不阻塞文档可检索上线；Neo4j 不可达、查询超时或未命中时静默降级为原有 Milvus + ES 混合检索，不阻断问答。
- **全链路可溯源与删除补偿一致性**：实体与关系均维护精确到 `documentId` + `chunkId` 的证据链；文档删除同步清理 Neo4j，失败时写入现有 `index_cleanup_task`（扩展 `target = 'NEO4J'`）由 Worker 定时排空，彻底杜绝孤儿图数据；支持 `source = MANUAL` 保护人工维护节点/边。

---

## 2. 总体架构

```mermaid
flowchart LR
    subgraph Worker["rag-worker（异步图谱构建与补偿）"]
        DOC["文档 READY 后投递\nKG_EXTRACT / REBUILD_KG"] --> EXT["KgExtractService\n批量切片 LLM 抽取"]
        EXT --> RES["EntityNormalizer\n归一化/别名合并"]
        RES --> STORE_W["Neo4jGraphStore\n参数化 Cypher 写入"]
        CLEAN["IndexCleanupScheduler\n排空 NEO4J 删除补偿"] --> STORE_W
    end

    subgraph Storage["存储层"]
        NEO4J["Neo4j 5.26 Community\n:Entity / :Chunk / :RELATES / :EVIDENCED_BY"]
        MYSQL["MySQL 8.4\nkb/doc 图谱状态 + index_cleanup_task"]
        MILVUS["Milvus 2.5\n（Chunk 向量）"]
        ES["Elasticsearch 8.14\n（BM25 关键词）"]
    end

    subgraph Api["rag-api（三路混合检索 + 问答 + 管理）"]
        Q["用户问题"] --> QR["QueryRewriteService\n改写 Query + 识别查询实体"]
        QR --> V["Milvus 向量召回"]
        QR --> K["ES BM25 召回"]
        QR --> G["KgRetrievalService\n种子匹配 → 1~2 跳 Cypher 子图遍历"]
        G --> EVI["EVIDENCED_BY / chunkIds 反查"]
        V & K & EVI --> RRF["RRF 三路融合 → Rerank → Parent 扩展"]
        G --> GCTX["图谱三元组上下文\n（独立 Token 预算）"]
        RRF & GCTX --> LLM["ChatOrchestrator\nSSE 流式生成 + 子图推送"]
    end

    STORE_W --> NEO4J
    G --> NEO4J
    V --> MILVUS
    K --> ES
    CLEAN --> MYSQL
```

---

## 3. 核心架构决策与取舍

| 决策点 | 选定方案 | 备选方案 | 选择理由 |
|---|---|---|---|
| **图存储引擎** | **Neo4j 5.26 Community**（Bolt 7687 + Browser 7474）+ `GraphStore` 接口抽象 | MySQL 邻接表 | 原生支持多跳路径遍历、最短路径与图算法扩展，避免关系库多层 JOIN/递归 CTE 性能瓶颈，为后续社区发现与深度图推理打好基础 |
| **Java 接入方式** | 官方 `org.neo4j.driver:neo4j-java-driver` 直写参数化 Cypher | Spring Data Neo4j (SDN) | 零 ORM 魔法与反射开销；与仓库 `MilvusClientWrapper` / `EsSearchClient` 风格完全一致；显式控制每条 Cypher 的 `tenantId`/`kbId` 过滤与查询超时 |
| **关系类型建模** | 固定关系类型 `:RELATES`，业务谓词存为 `relationType` 属性 | 按抽取谓词动态拼 Cypher 关系类型 | 彻底杜绝 Cypher 注入；支持中文/任意符号谓词；支持参数化 `MERGE` 与按 `(source, target, relationType)` 幂等合并 |
| **多租户隔离策略** | 社区版单库 `neo4j` + 全局节点/边强制 `tenantId` & `kbId` 属性 + 复合唯一键 `uid` | Neo4j 企业版 Multi-Database | 开源免费可本地一键 Docker 启动；`uid = "{tenantId}:{kbId}:{normalizedName}"` 从存储层杜绝跨租户实体串扰 |
| **删除一致性机制** | 文档删除时同步删 Neo4j，失败落库现有 `index_cleanup_task`（`target = 'NEO4J'`）由 Worker 异步排空 | 仅打 warn 日志 | 复用 `V28__index_cleanup_task.sql` 既有的 ES/Milvus 补偿机制，保证三引擎（ES + Milvus + Neo4j）删除最终一致 |
| **图谱抽取时机** | 文档 `INDEXING → READY` 后，投递独立 MQ 任务 `KG_EXTRACT` 异步执行 | 嵌在 `PARSE` 主流水线 `INDEXING` 之前 | LLM 抽取耗时长，不拖慢文档向量化上线；`CHAT` 模型未配置或限流时不阻断文档进入 `READY` |
| **查询实体识别** | 与 `QueryRewriteService.expand` 合并为单次 LLM 调用输出 `queries + entities`，辅以 Redis 高频实体词典子串匹配兜底 | 单独再调一次 LLM 做 NER | 零额外 LLM RTT 延迟；即使未开 Query 改写或 LLM 失败，词典兜底仍可命中图谱已有实体 |
| **前端可视化库** | 引入 `echarts`（`graph` 力导向图 + 缩放/拖拽/聚焦高亮） | `@antv/g6` / `cytoscape` | 与 React 18 / Vite 5 兼容成熟、按需引入体积可控、交互样式易与 Antd 5 统一 |

---

## 4. 基础设施与配置设计

### 4.1 `docker-compose.yml` 新增 Neo4j 服务

```yaml
  neo4j:
    image: neo4j:5.26-community
    container_name: rag-neo4j
    restart: unless-stopped
    environment:
      NEO4J_AUTH: ${NEO4J_USER:-neo4j}/${NEO4J_PASSWORD:-rag123456}
      NEO4J_server_memory_heap_initial__size: 512m
      NEO4J_server_memory_heap_max__size: 1g
      NEO4J_server_memory_pagecache_size: 512m
      TZ: Asia/Shanghai
    ports:
      - "${NEO4J_HTTP_PORT:-7474}:7474"
      - "${NEO4J_PORT:-7687}:7687"
    volumes:
      - neo4j-data:/data
    healthcheck:
      test: ["CMD-SHELL", "wget -qO- http://localhost:7474 || exit 1"]
      interval: 15s
      timeout: 5s
      retries: 12
```

### 4.2 应用配置（`rag-api` 与 `rag-worker` 共享 `rag.neo4j.*`）

```yaml
rag:
  neo4j:
    enabled: ${NEO4J_ENABLED:true}
    uri: bolt://${NEO4J_HOST:${MIDDLEWARE_HOST:127.0.0.1}}:${NEO4J_PORT:7687}
    username: ${NEO4J_USER:neo4j}
    password: ${NEO4J_PASSWORD:rag123456}
    database: ${NEO4J_DATABASE:neo4j}
    connection-timeout-seconds: 5
    query-timeout-seconds: 5
    max-connection-pool-size: 32
```

> Neo4j 不可达时：启动不阻塞（仅打 warn 日志），`Neo4jGraphStore.isAvailable()` 返回 `false`；检索侧自动降级，管理接口返回明确中文提示“知识图谱服务暂不可用”。

---

## 5. 数据模型设计

### 5.1 Neo4j 图谱 Schema

#### 节点类型（2 种）

1. **`:Entity`（实体节点）**
   - `uid`: `String`（全局唯一键：`"{tenantId}:{kbId}:{normalizedName}"`）
   - `tenantId`: `String`（租户 ID）
   - `kbId`: `Long`（知识库 ID）
   - `name`: `String`（展示名称）
   - `normalizedName`: `String`（归一化名称：去空白、全半角统一、英文小写）
   - `entityType`: `String`（实体类型，默认 `CONCEPT`）
   - `description`: `String`（多切片合并描述，上限 2000 字）
   - `aliases`: `List<String>`（别名列表）
   - `source`: `String`（`AUTO` / `MANUAL`）
   - `mentionCount`: `Integer`（被文档切片提及次数）
   - `createdAt` / `updatedAt`: `Long`（epoch millis）

2. **`:Chunk`（轻量切片引用节点，仅存引用键不存全文）**
   - `uid`: `String`（全局唯一键：`"{tenantId}:{kbId}:{chunkId}"`）
   - `tenantId`: `String`
   - `kbId`: `Long`
   - `documentId`: `Long`
   - `chunkId`: `Long`（对应 MySQL `chunk.id`）

#### 关系类型（2 种）

1. **`(:Entity)-[r:RELATES]->(:Entity)`（实体关系边）**
   - `uid`: `String`（`"{sourceUid}|{relationType}|{targetUid}"`）
   - `tenantId`: `String`
   - `kbId`: `Long`
   - `relationType`: `String`（业务谓词，如“依赖”“属于”“负责”）
   - `description`: `String`（关系说明，上限 1000 字）
   - `weight`: `Double`（关系权重，随证据累加）
   - `source`: `String`（`AUTO` / `MANUAL`）
   - `docIds`: `List<Long>`（支撑该关系的文档 ID 去重集合）
   - `chunkIds`: `List<Long>`（支撑该关系的切片 ID 去重集合）
   - `updatedAt`: `Long`

2. **`(:Entity)-[e:EVIDENCED_BY]->(:Chunk)`（实体-切片证据边）**
   - `tenantId`: `String`
   - `kbId`: `Long`
   - `documentId`: `Long`
   - `chunkId`: `Long`
   - `excerpt`: `String`（抽取依据短摘录，≤200 字）

#### 启动期自动初始化约束与索引（幂等 `IF NOT EXISTS`）

```cypher
CREATE CONSTRAINT entity_uid_unique IF NOT EXISTS FOR (e:Entity) REQUIRE e.uid IS UNIQUE;
CREATE CONSTRAINT chunk_uid_unique  IF NOT EXISTS FOR (c:Chunk)  REQUIRE c.uid IS UNIQUE;
CREATE INDEX entity_tenant_kb_norm  IF NOT EXISTS FOR (e:Entity) ON (e.tenantId, e.kbId, e.normalizedName);
CREATE INDEX entity_tenant_kb_type  IF NOT EXISTS FOR (e:Entity) ON (e.tenantId, e.kbId, e.entityType);
CREATE INDEX chunk_tenant_kb_doc    IF NOT EXISTS FOR (c:Chunk)  ON (c.tenantId, c.kbId, c.documentId);
CREATE INDEX relates_tenant_kb      IF NOT EXISTS FOR ()-[r:RELATES]-() ON (r.tenantId, r.kbId, r.weight);
```

### 5.2 MySQL 元数据扩展（Flyway `V30__knowledge_graph.sql`）

仅扩展状态与开关字段，不在 MySQL 重复存储图谱节点/边：

1. **`knowledge_base` 表新增字段**：
   - `kg_enabled TINYINT NOT NULL DEFAULT 0 COMMENT '是否启用知识图谱：0关闭 1开启'`
   - `kg_entity_types VARCHAR(512) DEFAULT NULL COMMENT '自定义实体类型JSON数组，空则用默认类型'`
   - `kg_status VARCHAR(16) NOT NULL DEFAULT 'IDLE' COMMENT '知识库图谱状态：IDLE/BUILDING/READY/FAILED'`
2. **`document` 表新增字段**：
   - `kg_status VARCHAR(16) NOT NULL DEFAULT 'NONE' COMMENT '文档图谱抽取状态：NONE/PENDING/EXTRACTING/READY/FAILED/SKIPPED'`
   - `kg_error VARCHAR(512) DEFAULT NULL COMMENT '文档图谱抽取最近一次失败原因'`
3. **复用 `index_cleanup_task`（V28 已有表）**：
   - 约定 `target` 字段支持 `ES` / `MILVUS` / `BOTH` / `NEO4J`（字段长度 `VARCHAR(16)` 无需修改 DDL，仅在 `V30` 注释说明并在代码中支持 `NEO4J`）。

---

## 6. 核心链路详细设计

### 6.1 异步图谱抽取流水线（`rag-worker`）

#### 6.1.1 任务类型与触发
复用现有 `rag.ingest` RabbitMQ 交换机与 `PipelineTaskEntity` / `IngestMessage`：
- 新增任务类型：`KG_EXTRACT`（单文档抽取）、`REBUILD_KG`（知识库级全量重建）。
- **自动触发**：`PipelineProcessor.parseFlow` 在文档 `setStage(doc, "READY", 100)` 之后，若 `kb.getKgEnabled() == 1`，则创建 `pipeline_task(type=KG_EXTRACT, status=PENDING)`、将 `doc.kg_status` 置为 `PENDING` 并投递 MQ 消息。
- **手动触发**：管理员可通过 API 触发单文档重抽取（`KG_EXTRACT`）或整库重建（`REBUILD_KG`）。

#### 6.1.2 切片合并与 LLM 抽取（`KgExtractService`）
1. **前置检查**：
   - 查询租户启用的 `CHAT` 模型（校验 `OutboundUrlValidator`）。未配置时标 `doc.kg_status = SKIPPED`，记录原因“租户未启用对话(CHAT)模型”，**不抛异常也不重试**。
   - 检查 `GraphStore.isAvailable()`，Neo4j 不可达时抛可重试异常进入 MQ 延迟重试队列。
   - 查询该文档全部有效 `CHILD` 切片（跳过无文本纯图切片）。
2. **上下文合并批处理**：
   - 按 `TokenCounter` 将同文档相邻短切片合并为抽取批次（目标 1000~1500 tokens/批，保留原始 `chunkId` 列表），减少 50%~70% LLM 调用次数并保留跨句上下文。
   - 批次间执行 `checkStop(doc)` 响应用户停止请求。
3. **抽取 Prompt 与结构化解析**：
   - 默认实体类型：`["人物", "组织", "产品", "系统", "概念", "文档", "事件", "指标"]`（若 `kb.kg_entity_types` 非空则覆盖）。
   - 要求 LLM 严格输出 JSON：
     ```json
     {
       "entities": [
         {"name": "名称", "type": "类型", "description": "简短描述", "aliases": ["别名1"]}
       ],
       "relations": [
         {"source": "起点实体名", "target": "终点实体名", "relation": "关系词", "description": "关系说明", "weight": 1.0}
       ]
     }
     ```
   - 容错处理：兼容 Markdown 代码块包裹；单批 JSON 解析失败或超时记 warn 跳过，仅全批次均失败时标记 `doc.kg_status = FAILED`。
4. **并发与限流配置**：
   - `rag.worker.kg.batch-concurrency: 2`、`rag.worker.kg.batch-max-tokens: 1500`、`rag.worker.kg.llm-timeout-seconds: 90`；复用 `TenantMqSemaphore`。

#### 6.1.3 幂等写入与孤儿回收（`Neo4jGraphStore`）
- **归一化规则**（`EntityNormalizer`）：`trim()` → 连续空白折单空格 → 全角转半角 → 英文转小写（保留中文原字）。
- **重抽取前清理**（`deleteByDocument(tenantId, kbId, docId)`）：
  1. 删除该文档的 `:Chunk {tenantId, kbId, documentId}` 节点及其所有 `:EVIDENCED_BY` 边（`DETACH DELETE c`）；
  2. 更新包含 `docId` 的 `:RELATES` 边：从 `r.docIds` 移除 `docId`（及对应 `chunkIds`）；若 `r.source = 'AUTO'` 且 `size(r.docIds) = 0`，则 `DELETE r`；
  3. 回收孤儿 `:Entity` 节点：若 `e.source = 'AUTO'` 且不再存在任何 `[:EVIDENCED_BY]` 边且不再存在任何 `[:RELATES]` 边，则 `DELETE e`；
  4. `source = 'MANUAL'` 的人工节点与边始终保留。
- **批量 `UNWIND` + `MERGE` 写入**：
  - 使用单事务批量 `UNWIND` Cypher 写入实体、切片引用、证据边与关系边，减少网络往返；
  - 实体合并时：保留 `MANUAL` 实体的名称与描述不被自动覆盖，`AUTO` 实体按长度补充描述，去重合并 `aliases` 并重算 `mentionCount`；
  - 关系若引用了未在 `entities` 中声明的实体名，自动 `MERGE` 默认类型为 `CONCEPT` 的实体，避免悬空边。

### 6.2 文档 / 切片 / 知识库删除一致性

- **单文档删除**（`DocumentAppService.delete`）：软删 MySQL 后调用 `graphStore.deleteByDocument(tenantId, kbId, docId)`；若 Neo4j 调用失败，写入 `index_cleanup_task(target = 'NEO4J', status = 'PENDING')`，由 Worker 定时排空。
- **单切片删除**（`ChunkAppService.delete`）：调用 `graphStore.deleteByChunk(tenantId, kbId, chunkId)`，回收仅由该切片支撑的孤儿 `AUTO` 节点/边。
- **知识库删除**（`KnowledgeBaseService.delete`）：调用 `graphStore.deleteByKb(tenantId, kbId)` 按批次 `CALL { ... } IN TRANSACTIONS OF 1000 ROWS DETACH DELETE` 清空该知识库全部节点与边。

### 6.3 图谱增强混合检索（`rag-api`）

在 `RetrievalService` 与 `ChatOrchestrator` 中集成，**仅当 `kb.kgEnabled == 1` 且 `graphStore.isAvailable()` 时激活**：

#### 6.3.1 查询实体识别（零额外 RTT）
1. **联合改写**：扩展 `QueryRewriteService.expand(...)` 返回 `RewriteOutcome(List<String> queries, List<String> entities)`，在现有改写 Prompt 中顺带提取 1~5 个核心实体名，不增加额外 LLM 调用。
2. **规则兜底**：从 Redis（5 分钟缓存，key `rag:kg:dict:{tenantId}:{kbId}`，缓存未命中时从 Neo4j 取该知识库 `mentionCount` Top-500 实体名与别名）对用户原问题做最长子串匹配，合并去重得到种子实体名列表。

#### 6.3.2 Neo4j 多跳子图召回（`KgRetrievalService`）
1. **种子匹配与 1~2 跳扩展（单次参数化 Cypher）**：
   - 按 `normalizedName IN $names`、`any(a IN e.aliases WHERE a IN $names)` 或前缀匹配命中最多 `kgSeedTopN`（默认 5）个种子节点；
   - 沿 `:RELATES` 扩展 1~`kgMaxHops`（默认 2）跳邻域，所有路径节点强制校验 `n.tenantId = $tenantId AND n.kbId = $kbId`，按路径长度升序 + 边 `weight` 降序截断，最多返回 `kgMaxTriples`（默认 20）条边与 25 个节点；
   - 同查询或二次批量查询取命中节点的 `[:EVIDENCED_BY]->(:Chunk)` 与命中边的 `chunkIds`。
2. **双路注入**：
   - **通道 A（Chunk 召回增强）**：按跳数与边权重聚合出 Top 关联 `chunkId`（自动过滤 MySQL 中已软删文档/切片），作为第 3 路排序列表注入 `RetrievalService` 的 **RRF 融合**（权重系数 `kgRrfWeight`，默认 `1.0`），再与向量/BM25 一起走 Rerank 与 Parent 扩展。
   - **通道 B（结构化图谱上下文）**：将高权三元组整理为简洁文本块（按 `TokenCounter` 截断至 `kgMaxTokens`，默认 1500 tokens）：
     ```text
     【知识图谱关联】
     - [系统] 订单中心 --(依赖)--> [系统] 库存服务（扣减与回滚库存）
     - [系统] 库存服务 --(部署于)--> [组织] 华东机房集群
     ```
     在 `ChatOrchestrator` 组装材料时，从总 `maxContextTokens`（12000）中为图谱文本预留上限，剩余预算分配给检索切片。

#### 6.3.3 动态配置与显式降级
- `EtcdService.RetrievalConfig` 新增热更字段：`kgMaxHops = 2`、`kgSeedTopN = 5`、`kgMaxTriples = 20`、`kgMaxTokens = 1500`、`kgRrfWeight = 1.0`。
- Neo4j 不可用、查询超时（5s）或无种子命中时，打 warn 日志并置 `graphAvailable = false`，主检索继续按 Milvus + ES 正常返回。
- SSE `search_result` 事件追加可选字段 `graphAvailable`、`graphNodes`、`graphEdges`（向后兼容）。

---

## 7. REST API 契约（`rag-api`）

新增 `KnowledgeGraphController`（路由前缀 `/api/v1/knowledge-bases/{kbId}/kg`）与 `KnowledgeGraphService`，DTO 集中定义于 `interfaces/dto/Dtos.java`：

| 方法与路径 | 权限 | 说明 |
|---|---|---|
| `GET /kg/stats` | KB 读权限 | 返回实体数、关系数、已抽取/待抽取/失败文档数、知识库 `kgStatus`、Neo4j 可用状态 |
| `GET /kg/graph?keyword=&entityType=&centerUid=&depth=1&limit=100` | KB 读权限 | 返回可视化子图 `{nodes, edges}`；`limit` 硬上限 200 防止前端渲染卡顿 |
| `GET /kg/entities?keyword=&entityType=&page=1&size=20` | KB 读权限 | 分页查询实体列表（含别名、提及次数、来源 `AUTO/MANUAL`） |
| `GET /kg/entities/{uid}/evidences` | KB 读权限 | 按 Neo4j 关联 `chunkIds` 反查 MySQL 返回文档名、页码与切片原文 |
| `POST /kg/entities` | 租户管理员 | 人工新增实体（`source = MANUAL`） |
| `PUT /kg/entities/{uid}` | 租户管理员 | 人工编辑实体名称/类型/描述/别名（自动置 `source = MANUAL`） |
| `DELETE /kg/entities/{uid}` | 租户管理员 | 删除实体及其关联边与证据 |
| `POST /kg/relations` | 租户管理员 | 人工新增实体间关系（`source = MANUAL`） |
| `DELETE /kg/relations/{uid}` | 租户管理员 | 删除关系边 |
| `POST /kg/rebuild` | 租户管理员 | 触发整库图谱重建（投递 `REBUILD_KG` 任务，幂等防重入） |
| `POST /kg/documents/{docId}/extract` | 租户管理员 | 触发单文档图谱抽取/重抽取（投递 `KG_EXTRACT` 任务） |

同时扩展存量知识库创建/更新接口（`KnowledgeBaseController` / `Dtos.java`），支持透传 `kgEnabled` 与 `kgEntityTypes`。

---

## 8. 前端交互设计（`knowledge-console`）

1. **知识库配置**（`KnowledgeBasesPage.tsx` / `KbDetailPage.tsx`）：
   - 创建/编辑知识库弹窗增加“启用知识图谱”开关（带提示：开启后将使用租户对话模型异步抽取实体与关系写入图数据库）与实体类型标签输入。
2. **知识图谱 Tab**（`KbDetailPage.tsx` 新增 `KnowledgeGraphPanel.tsx`）：
   - **顶部工具栏**：实体数/关系数/文档覆盖率统计、实体类型筛选、关键词搜索、节点数上限选择、“重建图谱”按钮、“新增实体/关系”按钮。
   - **图谱画布**：基于 `echarts` 力导向图（`series.type = 'graph'`），按 `entityType` 区分节点颜色，按 `mentionCount` 映射节点大小，支持缩放、拖拽、悬停高亮邻域、点击节点打开右侧详情抽屉、双击节点以该节点为中心展开 1~2 跳子图。
   - **详情抽屉**：展示实体描述、别名、来源标签（自动抽取/人工维护）、关联关系列表、**证据切片原文列表**（可跳转文档预览），并提供编辑/删除操作。
   - **文档列表状态列**：当 `kb.kgEnabled == true` 时，展示每篇文档的图谱抽取状态标签及“重抽图谱”快捷操作。
3. **问答页图谱路径展示**（`ChatPage.tsx`）：
   - 解析 SSE `search_result` 中的 `graphNodes` / `graphEdges`；当命中图谱时，在引用来源区旁展示可折叠的“知识图谱关联（N 条关系）”标签，展开显示命中的三元组路径。

---

## 9. 风险评估与缓解措施

| 风险 | 影响 | 缓解措施 |
|---|---|---|
| **Neo4j 单库多租户越权** | 跨租户节点/边泄露 | Controller 层强制 `requireKbAccess(kbId)`（跨租户 404）；`Neo4jGraphStore` 所有 Cypher 强制绑定 `$tenantId` 与 `$kbId` 参数，且 `uid` 内嵌 `{tenantId}:{kbId}:` 前缀；单测覆盖跨租户隔离 |
| **Cypher 注入** | 任意图查询/删除风险 | 关系类型固定 `:RELATES`，全部变量走 Neo4j Driver 参数绑定，禁止字符串拼接用户输入 |
| **Neo4j 宕机或删除失败** | 问答中断或孤儿图数据 | 检索侧 5s 超时 + 静默降级为 Milvus+ES；文档删除失败落库 `index_cleanup_task(target='NEO4J')` 由 Worker 异步补偿排空 |
| **LLM 抽取成本与耗时高** | 大文档消耗大量 Token 与 RPM | 默认关闭开关（Opt-in）；相邻短切片合并为 1000~1500 tokens/批减少调用量；异步脱离 `PARSE` 主链路；受租户并发信号量与配额管控 |
| **高连接度超级节点爆炸** | 2 跳遍历返回数万条路径导致 OOM/超时 | Cypher 层严格限制单跳度上限与总路径 `LIMIT`（`kgMaxTriples = 20`），配置驱动查询超时 5s |
| **大知识库前端渲染卡顿** | 浏览器卡死 | `/kg/graph` 接口强制 `limit <= 200`，默认返回高 `mentionCount` 核心子图，支持按中心节点下钻 |

---

## 10. 分期规划

- **Phase 1（本次 plan 完整实施）**：
  - `docker-compose.yml` 引入 `neo4j:5.26-community`
  - Flyway `V30__knowledge_graph.sql`（KB/Doc 状态开关）+ `rag-common` Neo4j Driver 自动配置与 `GraphStore` / `Neo4jGraphStore`
  - `rag-worker` 异步抽取（`KG_EXTRACT` / `REBUILD_KG`）、实体归一化、断点停止与 `NEO4J` 删除补偿排空
  - `rag-api` 图谱管理 CRUD + `QueryRewriteService` 联合实体提取 + `RetrievalService` 三路 RRF 融合 + `ChatOrchestrator` 上下文与 SSE 扩展
  - `knowledge-console` 知识库开关、ECharts 图谱可视化面板与问答图谱路径展示
  - 全链路单元测试（Cypher 参数与租户隔离、实体归一化、删除补偿、三路 RRF 融合与 Neo4j 降级）
- **Phase 2（后续演进，不在本次改动范围）**：
  - Neo4j 5 原生向量索引（Vector Index on `:Entity.embedding`）实现实体语义对齐与模糊召回
  - 引入 Neo4j GDS / Leiden 社区发现与社区摘要，支持全局宏观总结类问答（Global Search）
  - 前端同义实体一键合并与路径查询工具（两点间最短路径探索）
