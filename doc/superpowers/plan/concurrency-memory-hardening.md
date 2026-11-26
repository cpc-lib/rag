# 任务清单：并发 / 内存缺陷修复（第二轮）

> 关联 spec：[spec/concurrency-memory-hardening.md](../spec/concurrency-memory-hardening.md)
> 交付状态：**已完成，已提交（未推送）**
> 关联 commit：`763fb9b`、`c0cc7b3`、`d78d139`

---

## T1 [P0] SSE 增量推送移出事件循环 ✅

- 文件：`rag-api/src/main/java/com/rag/api/application/ChatOrchestrator.java`
- 改动：`runFinalStream` 中 `chatStream(...)` 之后、`doOnNext(...)` 之前加
  `.publishOn(Schedulers.boundedElastic())`；补 `import reactor.core.scheduler.Schedulers;`
- 验证：`mvn -f rag-api/pom.xml clean test` → 31 通过

## T2 [P0] 客户端断连时终止上游流 ✅

- 文件：`ChatOrchestrator.java`
- 改动：
  1. 新增私有静态异常 `ClientDisconnectedException extends RuntimeException`
  2. `runFinalStream` 的 `doOnNext` 改用 `sendDelta`，把 `IllegalStateException` 转为该异常
  3. `stream()` 新增 `catch (ClientDisconnectedException e)`：`persist` + `emitter.complete()`，不推送 error
- 验证：`mvn -f rag-api/pom.xml clean test` → 31 通过

## T3 [P0] 转码进程登记原子化 ✅

- 文件：`rag-worker/src/main/java/com/rag/worker/media/MediaTranscodeService.java`
- 改动：`runProcess` 中登记改 `runningProcesses.compute(...)`，finally 改
  `computeIfPresent(... l.isEmpty() ? null : l)`
- 验证：`mvn -f rag-worker/pom.xml clean compile -DskipTests` 编译通过

## T4 [P1] WebSocket 空订阅集合回收 ✅

- 文件：`rag-api/.../ws/MediaProgressWsHandler.java`、`DocProgressWsHandler.java`（同构）
- 改动：`afterConnectionClosed` 改为 `entrySet().removeIf(...)`，remove session 后空集合即删除 key
- 验证：`mvn -f rag-api/pom.xml clean test` → 31 通过

## T5 [P1] MQ 并发信号量 TTL 可配置 + release 用 DEL ✅

- 文件：`rag-worker/src/main/java/com/rag/worker/mq/TenantMqSemaphore.java`
- 改动：
  1. 注入 `@Value("${rag.worker.mq-concurrency-ttl-minutes:180}")`
  2. `RELEASE_SCRIPT` 改为 `DECR` 后 `<= 0` 则 `DEL`
  3. `expire` 改用该配置值
- 验证：新增 `rag-worker/src/test/java/com/rag/worker/mq/TenantMqSemaphoreTest.java`（3 个用例）；
  `mvn -f rag-worker/pom.xml clean test` → 73 通过

## T6 [P1] Embedding 失败取消剩余批次 ✅

- 文件：`rag-worker/src/main/java/com/rag/worker/infrastructure/llm/EmbeddingClient.java`
- 改动：`join` 循环外层 try/catch，失败时对全部 future `cancel(true)` 后原样抛出
- 验证：`mvn -f rag-worker/pom.xml clean test` → 73 通过

## T7 [验证] 全量回归 ✅

- `mvn -f rag-api/pom.xml clean test` → 31 通过
- `mvn -f rag-worker/pom.xml clean test` → 73 通过（含新增 3 个）
- 无新增 warning 类编译错误

## T8 [交付] 总结 ✅

- 按 api/worker 拆分 3 个 commit，工作区干净
- `.trae/specs/` 临时目录不纳入版本控制，正式规格落地到 `doc/superpowers/spec/` 与 `doc/superpowers/plan/`
