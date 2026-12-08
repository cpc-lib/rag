# 任务清单：知识图谱（GraphRAG）能力建设（Neo4j 版）

> 关联 spec：[spec/knowledge-graph.md](../spec/knowledge-graph.md)
> 交付状态：**已实施并推送**（`a191acb` 功能主体，`a521923` 抽取调优与修复）
> 基线 commit：`e882be0`

---

## 阶段一：基础设施与共享图存储层（`docker-compose.yml` + `rag-common` + Flyway）

### T1 引入 Neo4j 中间件与配置 ✅
- 文件：
  - 修改 `docker-compose.yml`：新增 `neo4j:5.26-community` 服务（7474/7687 端口、内存上限、健康检查、`neo4j-data` 卷）
  - 修改 `rag-api/src/main/resources/application.yml`、`rag-worker/src/main/resources/application.yml`：新增 `rag.neo4j.*` 配置项（支持 `MIDDLEWARE_HOST` / `NEO4J_HOST` / `NEO4J_PORT` / `NEO4J_USER` / `NEO4J_PASSWORD` 环境变量覆盖）
- 验证：`docker compose config` 校验通过，本地 `docker compose up -d neo4j` 健康检查通过

### T2 Flyway 迁移脚本 `V30__knowledge_graph.sql` 与元数据实体更新 ✅
- 文件：
  - 新增 `rag-api/src/main/resources/db/migration/V30__knowledge_graph.sql`：`knowledge_base` 新增 `kg_enabled`、`kg_entity_types`、`kg_status`；`document` 新增 `kg_status`、`kg_error`
  - 修改 `rag-common` 中 `KnowledgeBaseEntity.java`、`DocumentEntity.java` 及对应 `KnowledgeBaseMapper.xml`、`DocumentMapper.xml`
- 验证：`mvn -f rag-common/pom.xml clean install -DskipTests` 编译通过

### T3 `rag-common` 引入 `neo4j-java-driver` 与 `GraphStore` / `Neo4jGraphStore` ✅
- 文件：
  - 修改 `rag-common/pom.xml`：新增 `org.neo4j.driver:neo4j-java-driver` 依赖
  - 新增 `rag-common/src/main/java/com/rag/api/infrastructure/graph/`：
    - `Neo4jProperties.java` + `Neo4jAutoConfiguration.java`（注册到 `AutoConfiguration.imports`，支持 `rag.neo4j.enabled=false` 时降级为不可用空实现，启动期幂等初始化约束与索引）
    - `GraphModels.java`（`GraphEntity`、`GraphRelation`、`GraphEvidence`、`SubgraphResult`、`GraphStats` record）
    - `EntityNormalizer.java`（全半角统一、去空白、大小写归一、UID 生成）
    - `GraphStore.java` 接口
    - `Neo4jGraphStore.java` 实现（全部参数化 Cypher + 强制 `tenantId`/`kbId` 隔离：批量 `UNWIND` 合并实体/关系/证据、1~2 跳子图检索、高频实体词典查询、按 `documentId`/`chunkId`/`kbId` 清理并回收孤儿 `AUTO` 节点/边且保护 `MANUAL` 节点/边、人工 CRUD）
- 验证：新增 `EntityNormalizerTest`、`Neo4jGraphStoreTest`（验证 Cypher 参数绑定与租户隔离、不可用降级逻辑）；`mvn -f rag-common/pom.xml clean install` 通过

---

## 阶段二：异步图谱抽取与删除补偿（`rag-worker`）

### T4 Worker 侧 LLM 抽取客户端与批处理抽取服务 ✅
- 文件：
  - 新增 `rag-worker/src/main/java/com/rag/worker/infrastructure/llm/KgLlmClient.java`（复用 `ConnectionProvider.newConnection()` 与 `OutboundUrlValidator`，支持可配置超时与 JSON 容错提取）
  - 新增 `rag-worker/src/main/java/com/rag/worker/pipeline/kg/KgExtractService.java`（按 `TokenCounter` 合并相邻 `CHILD` 切片为 1000~1500 tokens 批次、并发控制、单批容错、检查 `stop_requested`、写入 `GraphStore`）
  - 修改 `rag-worker/src/main/resources/application.yml` 增加 `rag.worker.kg.*` 默认配置
- 验证：新增 `KgExtractServiceTest`（覆盖正常 JSON、Markdown 包裹 JSON、非法 JSON 单批降级、停止中断）；`mvn -f rag-worker/pom.xml test` 通过

### T5 接入 Worker 流水线状态机与 `NEO4J` 删除补偿 ✅
- 文件：
  - 修改 `rag-worker/src/main/java/com/rag/worker/pipeline/PipelineProcessor.java`：
    1. `parseFlow` 在文档置 `READY 100` 后，若 `kb.kgEnabled == 1` 自动投递 `KG_EXTRACT` 任务（不阻塞主流程）
    2. 新增 `kgExtractFlow(doc, kb)` 与 `rebuildKgFlow(kb)` 分支
    3. 未启用 `CHAT` 模型时标 `doc.kgStatus = SKIPPED`，不重试
  - 修改 Worker 侧 `index_cleanup_task` 定时排空调度器，新增 `target = 'NEO4J'` 分支调用 `graphStore.deleteByDocument(...)`
- 验证：补充单测验证 `KG_EXTRACT` / `SKIPPED` 与 `NEO4J` 补偿排空；`mvn -f rag-worker/pom.xml clean test` 全量通过

---

## 阶段三：图谱增强混合检索与管理 API（`rag-api`）

### T6 扩展检索动态配置与查询实体识别 ✅
- 文件：
  - 修改 `rag-api/src/main/java/com/rag/api/infrastructure/etcd/EtcdService.java`：`RetrievalConfig` 新增 `kgMaxHops`、`kgSeedTopN`、`kgMaxTriples`、`kgMaxTokens`、`kgRrfWeight`
  - 修改 `rag-api/src/main/java/com/rag/api/application/QueryRewriteService.java`：在现有改写 Prompt 中顺带提取查询实体，新增返回结构 `RewriteOutcome(queries, entities)`（兼容原 `expand` 方法）
- 验证：补充 `QueryRewriteServiceTest` 验证查询实体解析与降级

### T7 实现图谱检索服务并融入 `RetrievalService` 与 `ChatOrchestrator` ✅
- 文件：
  - 新增 `rag-api/src/main/java/com/rag/api/application/KgRetrievalService.java`（种子实体匹配 + Redis 实体词典兜底 + Neo4j 1~2 跳子图扩展 + 关联 `chunkIds` 聚合 + 格式化三元组上下文）
  - 修改 `rag-api/src/main/java/com/rag/api/application/RetrievalService.java`：
    1. 当 `kb.kgEnabled == 1` 且 `graphStore.isAvailable()` 时调用 `KgRetrievalService`，异常或超时静默降级
    2. 图谱召回的 `chunkIds`（过滤已删文档/切片）作为第 3 路列表参与 RRF 融合
    3. `RetrievalResult` 补充 `graphAvailable`、`graphNodes`、`graphEdges`、`graphContext`
  - 修改 `rag-api/src/main/java/com/rag/api/application/ChatOrchestrator.java`：
    1. 在 SSE `search_result` 中附带可选 `graphAvailable`、`graphNodes`、`graphEdges`
    2. 将 `graphContext` 按独立 Token 预算拼入问答材料
- 验证：新增 `KgRetrievalServiceTest`、`RetrievalServiceGraphTest`（验证三路 RRF 融合、跨租户隔离、Neo4j 异常降级）；`mvn -f rag-api/pom.xml clean test` 通过

### T8 图谱管理 API 与文档/知识库删除联动 ✅
- 文件：
  - 修改 `rag-api/src/main/java/com/rag/api/interfaces/dto/Dtos.java`：扩展 KB 请求/响应 DTO，新增图谱统计/子图/实体/关系/证据 DTO
  - 修改 `KnowledgeBaseService.java`、`DocumentAppService.java`、`ChunkAppService.java`：
    1. 支持读写 `kgEnabled` / `kgEntityTypes`
    2. 文档删除同步调用 `graphStore.deleteByDocument(...)`，失败时写入 `index_cleanup_task(target = 'NEO4J')`；切片/知识库删除联动清理 Neo4j
  - 新增 `KnowledgeGraphService.java`、`KnowledgeGraphController.java`（实现 spec §7 全部接口，严格 `AuthGuard` + `requireKbAccess` 校验，跨租户返回 404）
- 验证：新增 `KnowledgeGraphControllerTest`（覆盖租户隔离 404、人工增删改 `MANUAL` 标记、子图 `limit` 上限保护、Neo4j 删除失败落补偿表）；`mvn -f rag-api/pom.xml clean test` 通过

---

## 阶段四：前端控制台与可视化（`knowledge-console`）

### T9 安装 ECharts 与扩展前端 API/类型定义 ✅
- 文件：
  - 修改 `knowledge-console/package.json`：新增 `echarts` 依赖
  - 修改 `knowledge-console/src/api/types.ts`：补充知识库图谱字段及实体/关系/子图/证据类型
  - 新增 `knowledge-console/src/api/kg.ts`：封装 `/kg/*` 请求方法
- 验证：`cd knowledge-console; npm run typecheck` 通过

### T10 知识库图谱配置与交互式可视化面板 ✅
- 文件：
  - 修改 `knowledge-console/src/pages/KnowledgeBasesPage.tsx`：创建/编辑弹窗增加“启用知识图谱”开关与实体类型配置
  - 新增 `knowledge-console/src/components/KnowledgeGraphPanel.tsx`：ECharts 力导向图、顶部统计与筛选、重建图谱、双击节点下钻、节点详情抽屉（描述/别名/关系/证据切片原文）、人工增删改实体与关系
  - 修改 `knowledge-console/src/pages/KbDetailPage.tsx`：新增“知识图谱” Tab，并在文档列表增加图谱抽取状态与单文档重抽按钮
- 验证：`cd knowledge-console; npm run typecheck` 通过

### T11 问答页图谱关联展示 ✅
- 文件：
  - 修改 `knowledge-console/src/pages/ChatPage.tsx`：消费 SSE `search_result` 中的 `graphNodes` / `graphEdges`，在引用区展示可折叠的“知识图谱关联”三元组路径面板
- 验证：`cd knowledge-console; npm run typecheck; npm run build` 均通过

---

## 阶段五：全量回归与文档同步

### T12 全仓构建、单测回归与文档更新 ✅
- 回归命令：
  ```powershell
  mvn clean install -DskipTests
  mvn -f rag-api/pom.xml clean test
  mvn -f rag-worker/pom.xml clean test
  cd knowledge-console; npm run typecheck; npm run build
  ```
- 同步更新 `AGENTS.md`（§2.1 中间件启动列表补充 `neo4j`）、`README.md` 以及本 plan 的完成状态与关联 commit
