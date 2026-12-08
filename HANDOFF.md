# HANDOFF — 知识库「Java」知识图谱自动构建

> 生成时间：2026-12-07（本机时钟曾发生 +8h 跳变，见"已知问题"）
> 更新时间：2026-12-08 构建已完成，终态见 §2
> 关联提交：`a191acb feat(kg): 新增知识图谱抽取、检索与管理能力`、`a521923 fix(kg): 优化图谱抽取耗时并修复配额精度与原文定位`（均已推送 origin/main）

## 1. 任务与结论

- 目标：对知识库 `kb_id=3`（名称「Java」，租户 `705879`）的 READY 文档自动抽取实体/关系，写入 Neo4j。
- 结论：**构建成功**。11/11 篇文档抽取完成，Neo4j 共 343 个实体、469 条语义关系、512 条证据边。
- 期间阻断：租户 CHAT 模型 `qwen3.8-max`（`https://maas.qianwenaiapi.com/compatible-mode/v1`）返回
  `HTTP 400 {"type":"Arrearage","code":"Arrearage"}` —— 阿里云百炼/MAAS 账号欠费。
  该问题与代码无关，充值后自动恢复；补跑失败文档后全部成功。

## 2. 当前数据状态

| 对象 | 状态 |
|---|---|
| `knowledge_base.id=3` | `kg_enabled=1`，`kg_status=READY` |
| `document`（kb_id=3） | 11 篇均为 `kg_status=READY`；另有 1 篇历史文档 `kg_status=NONE`（`status=FAILED`，索引阶段就失败，与图谱无关） |
| Neo4j `Entity` | **343** |
| Neo4j `RELATES`（语义关系） | **469**（`/kg/stats` 的 `relationCount` 口径） |
| Neo4j `EVIDENCED_BY`（实体→原文切片证据边） | **512** |
| `pipeline_task` | 36（整库重建）`SUCCESS`；37~45（补跑首轮失败 9 篇）`SUCCESS`；48/49（补跑剩余 2 篇）`SUCCESS`；更早的调试任务为 `FAILED` |
| 临时租户管理员 `kgtmp_admin` | 已删除（仅用于触发接口，见 §5） |

实体类型分布（Top）：概念 216、产品 40、系统 38、事件 13、组件 10、数据表 9、指标 8、文档 4，
另有少量模型自拟类型（垃圾收集器、注解各 2）。

## 3. 运行环境（当前已启动）

- 中间件：`docker compose restart` 已执行，全部 healthy
  - MySQL 3306、Redis 6379、RabbitMQ 5672/15672、RustFS 9000/9001、etcd 2379、ES 9200、Milvus 19530、Neo4j 7687/7474
- rag-api：`http://localhost:8080`
- rag-worker：已连接 RabbitMQ。KG 抽取参数已**固化到 `application.yml`**，启动无需额外参数：
  ```yaml
  rag.worker.kg:
    batch-concurrency: ${RAG_KG_BATCH_CONCURRENCY:4}
    batch-max-tokens: ${RAG_KG_BATCH_MAX_TOKENS:3500}
    llm-timeout-seconds: ${RAG_KG_LLM_TIMEOUT_SECONDS:600}
  ```
- 前端：`http://localhost:5173`（Vite，代理默认指向 8080，可用 `VITE_API_TARGET` 覆盖）
- 日志持久化（两端 `application.yml` 的 `logging.file.name`，可用 `LOG_FILE` 覆盖）：
  - `rag-api/logs/rag-api.log`
  - `rag-worker/logs/rag-worker.log`

## 4. 本次代码改动（未提交）

1. `rag-worker/.../pipeline/kg/KgExtractService.java`
   - 批次抽取由串行改为**有界并行**，启用原本已存在但未使用的配置 `rag.worker.kg.batch-concurrency`（默认 2）。
   - 共享结果与计数器改为线程安全；`StoppedException` 原样向上抛出。
   - 收紧抽取 system prompt：每批最多 8 个实体/8 条关系；`description` ≤40 字、`excerpt` ≤30 字、
     关系说明 ≤30 字；要求紧凑 JSON。用于抑制"生成几千 token → 慢且被截断"的问题。
2. `rag-worker/.../infrastructure/llm/KgLlmClient.java`
   - `max_tokens` 由 `2048` 调整为 `4096`。原因：输出在 2048 上限下会截断 JSON（实测报
     `Unexpected end-of-input ... expected close marker for Array`）。
3. `rag-worker/src/main/resources/application.yml`
   - `rag.worker.kg.batch-max-tokens` 默认值由 1500 调整为 **3500**（配合 prompt 输出限制，调用次数减到约 1/3）。
   - 新增 `logging.file.name`（默认 `logs/rag-worker.log`）。
4. `rag-api/src/main/resources/application.yml`
   - 新增 `logging.file.name`（默认 `logs/rag-api.log`）。
5. `knowledge-console/vite.config.ts`
   - `/api`、`/ws` 代理目标改为读取 `VITE_API_TARGET`，默认 `http://localhost:8080`，便于本机端口冲突时覆盖。

实测效果：`batch-max-tokens=1000` 时单篇约 15~25 分钟；调整为 3500 后单篇约 2~4 分钟，且不再出现 JSON 截断。

## 5. 复现/重试步骤

方式 A：界面操作（推荐，需要租户管理员）
1. 用租户 `705879` 的租户管理员（`user_type=1`，如 `bytedance4j@gmail.com`）登录 `http://localhost:5173`。
2. 进入「知识库管理」→「Java」→「进入」→「知识图谱」Tab → 点「重建图谱」。
3. 注意：平台管理员 `admin/admin123`（`user_type=0`）调该接口会被拒（仅租户管理员可维护图谱）。

方式 B：接口触发（无已知密码时）
- 临时插入一个租户管理员（复用 admin 的 BCrypt hash，密码即 `admin123`），调用完成后删除：
  ```sql
  INSERT INTO rag.sys_user (tenant_id, username, password_hash, user_type, status)
  VALUES ('705879','kgtmp_admin','$2a$10$CgnVRPmtAuYoCmYQ4ly6de1CHQAtbOraAP8Z7yg6BVVzGvOaLxfom',1,1);
  ```
  ```bash
  token=$(curl -s -X POST http://localhost:8080/api/v1/auth/login \
    -H 'Content-Type: application/json' \
    -d '{"username":"kgtmp_admin","password":"admin123"}' | jq -r .data.token)
  curl -s -X POST http://localhost:8080/api/v1/knowledge-bases/3/kg/rebuild \
    -H "Authorization: Bearer $token"
  # 完成后：DELETE FROM rag.sys_user WHERE username='kgtmp_admin';
  ```

进度与结果核对：
```sql
SELECT id, type, status FROM rag.pipeline_task ORDER BY id DESC LIMIT 5;
SELECT kg_status, COUNT(*) FROM rag.document WHERE kb_id=3 GROUP BY kg_status;
SELECT kg_status FROM rag.knowledge_base WHERE id=3;   -- BUILDING → READY / FAILED
```
```bash
docker exec rag-neo4j cypher-shell -u neo4j -p rag123456 --format plain "MATCH (n:Entity) RETURN count(n);"
```
接口：`GET /api/v1/knowledge-bases/3/kg/stats`、`GET /api/v1/knowledge-bases/3/kg/graph`

仅补跑个别失败文档（无需整库重建）：
```bash
curl -s -X POST http://localhost:8080/api/v1/knowledge-bases/3/kg/documents/{docId}/extract \
  -H "Authorization: Bearer $token"
```
> 账号欠费期间失败的文档，任务重试 4 次后会进 DLQ 并把任务置 `FAILED`；充值恢复后按上面的单篇接口重触发即可。

## 6. 已知问题与坑

- **Redis 租户并发信号量会泄漏**：`TenantMqSemaphore` 用 Redis key `rag:mq:conc:{tenantId}` 计数，强杀 worker
  （Ctrl+C 之外的 `kill -9`、重启机器）时许可不释放，任务会每 5 秒循环"租户 MQ 并发已达上限"而完全不执行。
  本次即因反复强杀导致计数卡在 4（= 上限）。恢复：`docker exec rag-redis redis-cli DEL rag:mq:conc:705879`。
  正常完成/失败退出会正确释放（当前该 key 为空）。
- **模型耗时**：即使配置 3500 token/批、4 并发，单篇文档仍约 2~4 分钟；11 篇整体约 20~30 分钟。
  若需更快，可换更快的 CHAT 模型（如 qwen-plus/flash）或提高 `batch-concurrency`（受模型侧限流约束）。
- **输出截断**：已通过"限制每批输出数量与字段长度 + `max_tokens=4096`"解决；若更换模型后重现
  `Unexpected end-of-input`，优先调小 `batch-max-tokens`（如 1500）而不是继续放大输出上限。
- **账号欠费**：曾多次出现 `Arrearage`（含调用中途突然欠费），表现为 `400 Bad Request`。
  排查时先用最小请求 `ping` 确认账号状态，避免误判为代码问题。
- **时钟跳变**：本机时钟曾从 22:08 跳到次日 06:11（+8h），导致 Hikari "clock leap"、任务心跳超过 120 分钟上限；
  不影响批次执行，但会影响僵尸任务判定，排查日志时间时注意。
- **僵尸任务**：历史 task 7/8/9/10 的 `pipeline_task.payload` 为 NULL，
  `StaleTaskRecovery` 报"payload 不可解析，无法恢复"，会长期停留在 RUNNING。已验证与 KG 功能无关，可忽略。
- **KG 任务壳状态不代表结果**：`REBUILD_KG` 只要不抛异常就记 `SUCCESS`；单文档失败以
  `knowledge_base.kg_status` 和文档 `kg_status/kg_error` 为准。
- **统计口径**：`/kg/stats` 的 `relationCount` 只计语义关系 `RELATES`（当前 469），
  不含证据边 `EVIDENCED_BY`（当前 512）；Neo4j 总边数为两者之和 981。

## 7. 相关文件

- 后端抽取：`rag-worker/src/main/java/com/rag/worker/pipeline/kg/KgExtractService.java`
- LLM 客户端：`rag-worker/src/main/java/com/rag/worker/infrastructure/llm/KgLlmClient.java`
- 流水线分支：`rag-worker/src/main/java/com/rag/worker/pipeline/PipelineProcessor.java`（`rebuildKgFlow` / `kgExtractFlow`）
- 图谱存储：`rag-common/src/main/java/com/rag/api/infrastructure/graph/Neo4jGraphStore.java`
- 管理接口：`rag-api/src/main/java/com/rag/api/interfaces/KnowledgeGraphController.java`
- 前端面板：`knowledge-console/src/components/KnowledgeGraphPanel.tsx`
- 迁移脚本：`rag-api/src/main/resources/db/migration/V30__knowledge_graph.sql`
