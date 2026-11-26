# 并发 / 内存缺陷修复规格（第二轮审查）

> 适用模块：rag-api / rag-worker
> 关联 commit：`763fb9b`、`c0cc7b3`、`d78d139`

## 1. 背景

多租户 RAG 平台（`rag-common` / `rag-api` / `rag-worker` / `knowledge-console`）。
第一轮已修复：SSE 重复释放、调度线程饥饿、僵尸任务 CAS 重投、SSE 计数 Lua 原子化、
Chat 线程池 AbortPolicy、PDF 混合内存加载、配额 TOCTOU、TaskHeartbeat 上限、
ffprobe 输出限读与日志尾读、ParseService 图片资产上限。

第二轮对剩余子系统做只读审查，目标是**只修真实缺陷，不重构、不改接口、不动默认配置语义**。

## 2. 审查后确认无需改动的子系统

| 位置 | 结论 |
|---|---|
| ChatController 线程池 | SynchronousQueue + max 64 + AbortPolicy，拒绝路径已 release 并回错误；SSE 不占 Tomcat 请求线程 |
| SseConnectionGuard | INCR+EXPIRE 同脚本，release 用脚本防负值 |
| RetrievalService | 单次请求内全部为局部集合，引用内容受 token 预算截断；无共享可变状态 |
| LlmClient.build() 每次新建 WebClient | 有意为之（newConnection 单例 provider，不池化避免空闲连接被 RST），仅分配开销，非泄漏 |
| Sha256Consumer | 已 8KB 缓冲流式计算，不整文件入内存 |
| ObjectStorage / StorageConfig | S3Client 单例、连接/套接字超时显式；下载流由调用方 try-with-resources 关闭 |
| FileLibraryService.downloadStream | 明确返回原始流给 Controller 流式输出，不读入内存 |
| IndexReconcileService | 按文档分页取 chunk id 比对，逐文档释放，无全库常驻 |

## 3. 缺陷清单与修复方案

### P0-1 SSE 增量在 Reactor Netty 事件循环线程内做阻塞写

- 位置：`rag-api/.../ChatOrchestrator.java` `runFinalStream` 的 `doOnNext`、`send`
- 根因：`chatStream(...).doOnNext(delta -> { answer.append; send(emitter,...) }).blockLast()`。
  `send` 内部是 Servlet 同步写响应（真实 socket 写），却运行在 reactor-netty 的共享事件循环线程上。
  浏览器消费慢或网络抖动时，该写会阻塞事件循环；多个并发 SSE 会话共享同一 LoopResources，
  互相拖慢甚至导致上游 SSE 读取停滞。
- 修复：在 `chatStream(...)` 与 `doOnNext` 之间插入 `.publishOn(Schedulers.boundedElastic())`，
  使增量解析后的推送在弹性线程池执行，事件循环只负责读帧。
- 提交：`763fb9b`

### P0-2 客户端断连后不终止上游 LLM 流，继续烧 token 与线程

- 位置：`ChatOrchestrator.java` `send` 的 `catch (IllegalStateException ignored)`、`runFinalStream`
- 根因：客户端断开后 `emitter.send` 抛 `IllegalStateException` 被静默吞掉，`Flux` 继续拉取上游
  SSE，`blockLast()` 直到模型输出完（最长 `rag.llm.timeout-seconds`）才返回。期间占用一个
  `chat-sse-*` 线程和一次完整 LLM 计费。
- 修复：新增私有异常 `ClientDisconnectedException`；`runFinalStream` 改走 `sendDelta`，将
  `IllegalStateException` 转为该异常抛出，使 `blockLast()` 立即抛错并 dispose 上游订阅；
  `stream()` 新增断连分支：保留已生成的部分答案留痕、不再推送 error、`emitter.complete()`。
- 提交：`763fb9b`

### P0-3 并行分段转码的进程登记存在竞态，停止转码可能杀不掉 ffmpeg

- 位置：`rag-worker/.../MediaTranscodeService.java` `runProcess` 的登记与 finally 清理
- 根因：`computeIfAbsent` 加列表后又 `runningProcesses.remove(id, list)`，并行分段时某段先结束
  会把整个 key 移除，其余仍在跑的 ffmpeg 失去登记；另有窗口竞态可把进程加入孤儿列表。
- 修复：登记与注销都改为对 map 的原子 compute：
  - 登记：`runningProcesses.compute(id, (k, l) -> { (l==null?new CopyOnWriteArrayList<>():l).add(p); return l; })`
  - 注销：`runningProcesses.computeIfPresent(id, (k, l) -> { l.remove(p); return l.isEmpty() ? null : l; })`
- 提交：`d78d139`

### P1-1 WebSocket 进度订阅表残留空集合

- 位置：`rag-api/.../ws/MediaProgressWsHandler.java`、`DocProgressWsHandler.java`
- 根因：`afterConnectionClosed` 只从集合 remove session，集合变空后 key 不删，每个被订阅过的
  `fileId`/`docId` 永久留一个空 `Set`，并每次关闭都全表 O(n) 扫描。
- 修复：关闭回调改为遍历 `entrySet()`，remove 后若集合为空则 `subscribers.remove(k, set)`。
- 提交：`c0cc7b3`

### P1-2 租户 MQ 并发信号量 TTL 10 分钟不续期，长任务期间限流失效

- 位置：`rag-worker/.../mq/TenantMqSemaphore.java`
- 根因：`INCR` 后仅当计数为 1 时 `EXPIRE 10min`，任务运行超过 10 分钟 key 过期，
  租户并发额度被清零；另外 key 过期后 `release` 会 `SET 0` 留下一个无 TTL 的常驻 key。
- 修复：
  1. TTL 改为可配置 `rag.worker.mq-concurrency-ttl-minutes`，默认 180（> `task-heartbeat-max-minutes` 120）
  2. `release` 脚本改为 `DECR` 后若 `<= 0` 则 `DEL`
- 提交：`d78d139`

### P1-3 Embedding 批次失败后剩余批次不被取消

- 位置：`rag-worker/.../llm/EmbeddingClient.java`
- 根因：任一批次失败时 `f.join()` 立即抛 `CompletionException`，其余已提交/在跑的批次
  继续占用 `embedding-batch-*` 线程与请求配额，结果被丢弃；MQ 重试会再叠加一轮。
- 修复：`join` 循环外层 try/catch，失败时对 `futures` 中未完成的 future 逐个 `cancel(true)`
  后原样抛出。
- 提交：`d78d139`

## 4. 仅记录、本次不改（设计取舍或成本不划算）

| 项 | 位置 | 决策与理由 |
|---|---|---|
| 媒体/SHA256 线程池已满时 CallerRuns 在监听线程跑任务 | `rag-worker/.../config/ExecutorConfig.java` | 需要独立的重投机制（RetryPublisher 仅支持 IngestMessage），改动面大于收益 |
| ParseService 整文件 readAllBytes | `rag-worker/.../pipeline/ParseService.java` | 上传侧已限 50MB，ingest-concurrency 默认 2，峰值可控 |
| stopRequested / WorkerRegistry/EtdService 的 keepalive 句柄覆盖 | 多处 | 均为有界 / 启动期一次性，不构成持续增长 |
| retry 队列 per-message TTL 队头阻塞 | `RetryPublisher.java` | 只影响重试时效，不影响正确性 |

## 5. 变更文件与验证

| 文件 | 类型 | 验证 |
|---|---|---|
| `rag-api/.../ChatOrchestrator.java` | 修改 | api 31 单测通过 |
| `rag-api/.../ws/MediaProgressWsHandler.java` | 修改 | api 31 单测通过 |
| `rag-api/.../ws/DocProgressWsHandler.java` | 修改 | api 31 单测通过 |
| `rag-worker/.../media/MediaTranscodeService.java` | 修改 | worker 73 单测通过 |
| `rag-worker/.../mq/TenantMqSemaphore.java` | 修改 | worker 73 单测通过 |
| `rag-worker/.../llm/EmbeddingClient.java` | 修改 | worker 73 单测通过 |
| `rag-worker/src/test/.../TenantMqSemaphoreTest.java` | 新增 | 3 个用例通过 |
