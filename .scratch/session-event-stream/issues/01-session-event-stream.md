# 01: 会话事件总线 + 非阻塞 send + SSE events

**What to build:** 三个新端点，一条线：`POST /api/chat/send` 立刻回 202，任务在业务线程池上跑；
`GET /api/chat/events` 是会话级 SSE 订阅，连上先收一条 `run.snapshot`；`POST /api/chat/abort`
按会话停掉活动 run。事件在 `ChatEventBus` 里带会话内单调 `seq`，**不落库**。
`/api/chat` 与 `/api/chat/stream` 一个字节不改。

**裁决：** [ADR-0073](../../../docs/adr/0073-session-event-stream.md) 裁决一至四

**Blocked by:** —

**Status:** resolved

## 做什么

1. **事件类型**（`claw4j-core` 的 `domain.turn.TurnEvent`）：`chatId`、`seq`（会话内单调）、`type`、
   `text`、`executionId`、`at`。类型：`run.started` / `run.snapshot` / `text.delta` / `run.finished` /
   `run.failed`。工具那两类在票 02。
2. **`TurnEventSink`（core 接口）+ `ChatEventBus`（channel 实现）**：按 `chatId` 分组，
   订阅者 `CopyOnWriteArrayList`，发布走 `seq` 自增。**不落库、不重放文本**。
3. **`run.snapshot`**：订阅建立时先发一条（阶段 + 这一轮开始的时刻），没有活动 run 就是 `idle`。
   它的 `seq` 固定 0：不属于事件序列，客户端不拿它排序。
4. **一个会话同时只允许一个 run**：撞上活动 run 回 `409`（不是 429——不是过载，是这个会话忙）。
5. **`/send` 不回 `runId`**（复查后改的）：一个会话只有一轮，前端靠"有没有活动 run"就能渲染，
   `executionId` 只在收尾事件里带出来对账。`AgentPort` 一行不动。
6. **`POST /api/chat/abort`**：按 `chatId` 取消（对应 OpenClaw 的 `chat.abort {sessionKey}`）。
   没有活动 run 回 `404`，不静默成功——静默成功会让按钮看起来"停住了"，其实什么都没停。
7. **翻译只留一份**：`HttpChatController#inbound` 抽成 `ChatInbound`，两个控制器共用。
   里面有两条不能各写一遍的判断（认人失败 401、`notifyPolicy` 拼错 400）。

**不新建控制器会更好吗**：不好。`HttpChatController` 那 10 条用例是"旧端点没被带偏"的回归网，
新端点和它挤在一个类里，任何一处改动都会让那张网同时罩住两边、分不清是谁破了。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 提交立刻返回 | `ChatTurnControllerTest#sendReturnsBeforeTheRunFinishes` | 提交挂到模型跑完才返回，占住请求线程 | ✅ |
| 两个连接收到同一份块 | `ChatEventBusTest#everySubscriberGetsTheSameDeltas` | 只有第一个订阅者收到 | ✅ |
| 订阅先快照、断了就退订 | `ChatTurnControllerTest#eventsGiveSnapshotThenDeltasAndStopOnClose` | 第一条不是快照；断了之后还往死连接写 | ✅ |
| 一个会话只能一个 run | `ChatTurnControllerTest#secondSendIsRejectedWhileRunning` | 第二次也 202，两条流交错 | ✅ |
| 停能传到模型调用 | `ChatTurnControllerTest#abortStopsTheRunOrSaysThereIsNone` | 204 了但线程没被 interrupt | ✅ |
| 没在跑时停要 404 | 同上（前半段） | 静默 204 | ✅ |
| 跑完回到空闲、能再提交 | `ChatTurnControllerTest#finishesAndReturnsToIdle` | 快照永远停在 executing | ✅ |
| 快照带阶段与开始时刻 | `ChatEventBusTest#snapshotTellsIdleOrPhase` | 快照只有 idle，没有阶段 | ✅ |
| seq 会话内单调 | `ChatEventBusTest#seqIsMonotonicPerChat` | 两个会话共用一个计数器 | ✅ |
| 一个订阅者坏了不影响别人 | `ChatEventBusTest#brokenSubscriberDoesNotStarveOthers` | 抛异常的那个把整条 fan-out 打断 | ✅ |
| 退订后不再收到 | `ChatEventBusTest#closedSubscriptionStopsReceiving` | 退订无效 | ✅ |

复核：2026-12-04 `./mvnw -o -pl claw4j-channel -Dtest='ChatEventBusTest,ChatTurnControllerTest,HttpChatControllerTest' test`
（21/21 绿，其中 `HttpChatControllerTest` 10 条未改）。

**取消用例验过会红**：把 `run.bind(...)` 那行去掉，`abortStopsTheRunOrSaysThereIsNone` 立刻
`取消没传到模型调用` —— 而端点照样回 204，界面看起来"停住了"。

## 缺口

- **订阅超时借 `stream-timeout`**：到点断开、客户端重连。没有独立的"订阅最长多久"配置项，
  等真有人嫌它短再说——现在多一个键，就多一个会被配错的地方。
- **事件流没有心跳**：SSE 空闲久了可能被中间代理掐。本地演示不受影响，反向代理部署时会撞。
- **多端只读同一份**：不做"谁在看"的租约（ADR-0073 的"不做什么"）。
