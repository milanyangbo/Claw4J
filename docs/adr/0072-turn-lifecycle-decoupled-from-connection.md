# ADR-0072：一轮的生命周期不绑在连接上

**日期**：2026-12-03
**状态**：proposed

**修订（2026-12-04）**：本文说"客户端回来时用 `GET /api/sessions/{id}/messages` 读得到"，
那只覆盖**已落定**的消息；正在跑的那一轮在库里还没有，人回来只能看到一个"没有下文"的会话。
补法是 ADR-0073 的会话级事件流：任务仍然不绑在连接上（本文裁决二不变），客户端除了读 transcript，
还能重新订阅这一轮。裁决一（不建表、消息只有一份）同样不变——事件流在内存里，不落库。

## 背景

这一轮起因是一次实跑：流式默认 `stream-timeout` 是 60 秒，模型跑到第 60 秒被切断，客户端拿到
`503`，库里**一条审计都没写**，那一轮 7160 个 token 白烧。顺着这条线看下去，问题不是超时值太小，
是三处叠在一起：

一、**超时会中断模型调用**。`HttpChatController` 里 `emitter.onTimeout(() -> agent.cancel(true))`，
`cancel(true)` 一路传到模型调用。所以"超时"不是"断开但结果还在"，是"这一轮到此为止，钱已经花了"。

二、**客户端离开同样中断**。同一个方法里还有 `onCompletion(() -> agent.cancel(true))` 与
`onError(() -> agent.cancel(true))`。用户切个页面、刷新一次、网络抖一下，这一轮就被杀掉。而
"切走再回来"是聊天界面最常见的动作。

三、**没有"这一轮还在跑吗"的答案**。会话回看接口 `GET /api/sessions/{id}/messages` 读的是
`ai_session_event`，只有**已经落库的消息**。一轮正在跑时，用户看到的是"最后一句是他自己说的"，
分不清是"还在处理"还是"已经死了"。

对照 OpenClaw 的形状：它的一轮跑在会话里，transcript 是一份 append-only 的消息日志
（`type` / `id` / `parentId` / `timestamp`），客户端重连后**读 transcript**，而不是"把断掉的流接上"。
连接对它只是观察窗口，窗口关了任务照跑。我们缺的正是这一条：任务的生命周期绑在 HTTP 连接上。

## 裁决

### 一、transcript 不新建：它就是 `ai_session_event`

ADR-0029 裁决三已经判过"消息不搬、不建 `transcript_events`"，理由是两份真相。这条不变，本轮
只是把**对应关系写死**，让"对齐"可核对：

| OpenClaw transcript | 我们的 `ai_session_event` | 说明 |
| --- | --- | --- |
| 文件按 session 切 | `session_id` 列 | 我们是共享库（ADR-0005），它是一人一文件 |
| 一行一条，只追加 | 只插入，从不更新正文 | Spring AI 写，我们只读 |
| `type`（message / compaction / …） | `message_type`（USER / ASSISTANT / TOOL / SYSTEM） | 取值域不同，语义同层 |
| `id` | `id`（主键） | 客户端拿它做去重与定位 |
| `timestamp` | `timestamp` + `seq`（自增） | 我们多一列严格序：同一毫秒内两条消息靠它定先后 |
| `parentId`（分支） | `branch` | 都用得少，但形状在 |
| 正文 | `message_content` + `message_data` | 它把 tool_use 放在 message 的 content block 里，我们放在 `message_data` |

**所以本轮不建表、不加列。** 再造一张"轮事件表"就是 ADR-0029 明确否掉的那件事，而且会让
"这一轮说了什么"变成两份。

### 二、连接的离开不等于任务的终止

三行回调改成一行：

| 回调 | 原来 | 改成 | 为什么 |
| --- | --- | --- | --- |
| `onTimeout` | `cancel(true)` | `cancel(true)`（不变） | 超时是**我们自己定的止损**：这个数是配置，不是意外 |
| `onError` | `cancel(true)` | 不 cancel | 客户端断开、网络错误都走这里，那不是"任务该停"的理由 |
| `onCompletion` | `cancel(true)` | 不 cancel | 正常结束由 future 自己收尾；客户端断开时任务该继续跑完并落库 |

客户端走了之后 `emitter` 再 `send` 会抛异常。现在每次都 `completeWithError`，等于每块都刷一条
错误日志。改成一个"连接已死"的标记：第一块失败后置位，后续直接丢弃。

**代价，说清楚**：断线后任务继续跑，token 照烧，而没有任何人在看。这是解耦的必然结果，OpenClaw
也一样（它靠 run 记录事后对账）。接受它的理由是另一半更坏：现在断一根网线就让这一轮的钱全白花。

### 三、重连不重放 token，读历史

SSE **不加** `from` / `Last-Event-ID` 续传。理由是重放不了：token 增量从来不落库，落库的是消息。
硬做续传要么把每个 token 写库（量级不对），要么"续上之后前面半句没了"（更坏）。

客户端的正确动作是：重连 → `GET /api/sessions/{id}/messages` 拿已经落库的轮 → 有缺就等，
再重读。判据不靠服务端给状态，靠数据本身：**最后一条是 user、没有对应的 assistant，就是还没落定**。
这个判据对"还在跑"和"跑挂了"都给同一个答案，而那正是客户端要的——两种情况都该显示"没结果"。

不加 `running` 字段的理由：它要从 sessionId 反查会话节点键（`SessionKeys.conversationKeyOf`
需要 owner + channel + chatId，而回看接口只有 sessionId），成本高，且只解决"多显示一行状态"。
真要做，该做的是一次查询把两者都带出来，不是加一个每次都要多跳一层的字段。

## 修订记录

- **ADR-0027 里"一轮答完它就作废"仍然成立**：`executionId` 依旧不对外，也依旧没有"按 executionId
  取回一件事"的接口。本轮改的是**连接与任务的关系**，不是"一轮的身份"。事后要找回来的路径是
  会话（`/api/sessions/{id}/messages`），不是 executionId。
- **ADR-0053（待批即本轮结束）不受影响**：审批挂起仍然是"这一轮到此为止、批准后另起一轮"。那是
  一个**有意**的结束，与"连接断了"不是同一类。
