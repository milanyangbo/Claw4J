# 01: 客户端离开不中断任务，只有超时止损

**What to build:** `HttpChatController` 只把 `onTimeout` 绑到 `agent.cancel(true)`；
`onError` / `onCompletion` 不再取消。连接断了之后 AgentPort 继续跑，结论由 Spring AI 的 ChatMemory
正常落进 `ai_session_event`，客户端回来用 `GET /api/sessions/{id}/messages` 读得到。

**裁决：** [ADR-0072](../../../docs/adr/0072-turn-lifecycle-decoupled-from-connection.md) 裁决二

**Blocked by:** —

**Status:** resolved

## 做什么

1. **三条回调收成一条**：抽成 `bindLifecycle(SseEmitter, CompletableFuture)`，里面只有
   `onTimeout → cancel(true)`。抽成方法是因为这个判断错了没有任何报错：连接断得干干净净，
   日志一行错误都没有，只是结论永远不出现。
2. **连接死了就不要再写**：新增 `Connection`（连接 + 一个 `open` 标记）。第一块写失败就置死，
   后续块直接丢弃——原来每块都 `completeWithError`，等于每一块往日志里打一行，把真正的错误埋掉。
3. **留一行交接日志**：任务跑完时若连接已断，打一行 INFO「结论已落进会话」。审计记的是
   "交付给通道"而不是"写进了连接"，对账时"这条送到没有"要能凭这一行说清。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 连接收尾不取消任务 | `HttpChatControllerTest#leavingDoesNotCancelTheTurn` | `agent.isCancelled()` 为 true | ✅ |
| 超时仍然取消（止损不能丢） | 同上（同一方法的后半段） | 超时回调跑完 `isCancelled()` 仍为 false | ✅ |
| 正常推块与结束帧不受影响 | `HttpChatControllerTest#streamPushesChunksAndCompletes`（原有） | — | ✅ |

复核：2026-12-03 `./mvnw -o -pl claw4j-channel -am -Dtest=HttpChatControllerTest test`（10/10 绿）。
**这条用例验过会红**：把 `onCompletion → cancel` 加回去，立刻 `expected: <false> but was: <true>`，
失败信息就是那句「连接走了不该把这一轮带走」。

## 缺口

- **审计仍记 `SENT`**：`HttpChatChannel` 的送达判定看的是 `onChunk` 有没有被调用，而我们吞掉了
  写连接的失败。所以"客户端没收到、审计说送了"这个偏差还在，靠那行交接日志补偿。
  要真修得把"写没写出去"回传给通道层，那是 `AgentPort.stream` 的契约改动，不在本票。
- **断线期间的 token 增量永久丢失**：重连只补已落库的消息（ADR-0072 裁决三）。
- **没有"还在跑"的接口**：客户端靠"最后一条是 user、没有 assistant"判断（spec 的"不做什么"）。
- **没在真实断线场景下验过**：用例是手动触发回调，真实场景（curl 中途 Ctrl-C、浏览器关页面）
  要按 `README-demonstration.md` 的那一步跑一次。
