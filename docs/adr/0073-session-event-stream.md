# ADR-0073：提交与观察分开，事件流是会话的

**日期**：2026-12-04
**状态**：accepted

## 背景

ADR-0072 判了"一轮的生命周期不绑在连接上"：客户端走了任务照跑，结论落进 `ai_session_event`。
它解决的是"钱白不白花"，没解决"人还能不能看"。

一次演示把它照出来了：一轮要跑十几分钟（查资料、写代码、改代码），中途刷新一下，屏幕上就只剩
一句"最后说话的是你自己"，没有任何地方能看出这一轮还在跑、跑到哪了。会话回看接口读的是**已落定**
的消息，正在跑的那一轮在库里根本不存在。

三处缺口：

1. **没有会话级的事件入口**。`POST /api/chat/stream` 把提交与观察绑在一次请求上，请求断了就没有
   第二个入口。
2. **过程事件不进流**。`AgentPort#stream` 只回调文本块；工具开始/结束、审批挂起、这一轮起止都不在
   流里，`ai_session_event` 也没有 TOOL 行。
3. **客户端不知道 `runId`**。`/api/chat` 回 `executionId`，`/stream` 不回。

## 对照 OpenClaw（`docs.openclaw.ai`，2026-12-04 复查）

| 它 | 出处 | 我们改前 | 本轮 |
| --- | --- | --- | --- |
| `chat.send` 立即确认，回答走会话事件；重发同 `idempotencyKey` 返回 `in_flight` / `ok` | Control UI | 提交与观察是同一次请求 | `/send` 202 + `/events` 订阅 |
| 选中会话与待发箱各持独立订阅 | Control UI | 无订阅 | 按会话订阅 |
| 首屏 24 条，向上翻页靠 cursor，读失败有一分钟恢复预算 | Control UI | 一次给完 | **不做**（记缺口） |
| 断线只显示重连中，不重放写操作 | Control UI | 断线即失联 | 重连靠快照对齐，不重放 |
| 工具活动连续合并成一份日志，跑完折叠成 `Worked for 2m 3s · 2 failed` | Control UI | 无 | 票 02 发事件，票 03 折叠 |
| 工具进度只用网关明确公开的文本，不用参数与原始输出 | Control UI | — | 事件不带参数与输出 |
| working 是独立状态（执行 / 启动 / 审批）+ 计时 | Streaming and chunking | 无 | 快照带阶段与开始时刻 |
| `chat.abort` 按 `sessionKey` 停掉活动 run | Control UI | 只有超时取消 | `/abort` |

**照形状不照传输**：它用 WS，我们用 SSE（已有）。要点是"流是会话的，不是请求的"。

## 裁决

### 一、提交与观察分开

| 端点 | 语义 |
| --- | --- |
| `POST /api/chat/send` | 提交，202 立刻返回；任务在 `claw4jStreamExecutor` 上跑 |
| `GET /api/chat/events` | 会话级 SSE 订阅；连上先给一条 `run.snapshot` |
| `POST /api/chat/abort` | 按会话停掉活动 run；没有就 404 |

`/api/chat`、`/api/chat/stream` 一个字节不改：curl 演示与既有用例继续走它们，它们同时也是
"新能力没把旧路径带偏"的回归网。

### 二、事件流是观察窗口，不是第二份真相

消息仍然只有 `ai_session_event` 一份（ADR-0029 裁决三、ADR-0072 裁决一都不翻）。事件在进程内存里，
**不落库、不重放**：

- 断线期间流过去的增量永久丢失，重连看到的是"现在的状态 + 之后的新增量"；
- 进程重启后事件流为空，能看的是已落定的消息。

要连"前半句"一起补，只有两条路：每个 token 写一次库（量级不对），或者"续上之后前半句没了"。
两条都比现状差。这一条与 ADR-0072 的"不做 SSE 续传"是同一个判断，不是反复。

### 三、一个会话同一时刻只有一轮

`/send` 撞上活动 run 回 **409**（不是 429：不是整机忙，是这个会话忙）。两条并行的流在同一个会话里，
事件交错着来，人分不清哪句是哪一轮；而 transcript 那边本来就是按顺序一前一后写的。

### 四、`/send` 不回 runId，也不改 `AgentPort`

一个会话只有一轮，客户端靠"有没有活动 run"就能渲染；`executionId` 只在收尾那条事件里带出来对账。
所以不需要向 Agent 侧要编号，`AgentPort` 契约一行不动。

### 五、工具事件从框架观测发

`AgentAutoConfiguration` 包装 `ToolCallback` 的那一处（`MeteredToolCallback`）已经拿得到工具名、
耗时与成败，在那里发 `tool.started` / `tool.finished`。不改 `AgentPort`，也不改审计：
审计记"谁批准了、命中了什么"，事件流只回答"它在用什么"，所以事件**不带参数与输出**。

**修订（2026-12-04，票 02 落地时改）**：原文是"从 `MeteredToolCallback` 旁路发"，用户裁决
"用官方的，功能受限就等官方升级，不要自己包装"。查过 2.0.2 的 20 个 jar：
`streamToolCallResponses` 与 `internalToolExecutionEnabled` **两个开关都不存在**；
但 `DefaultToolCallingManager#executeToolCall` 自己开一条 `spring.ai.tool` 观测，
并用 `Observation#observe(Supplier)` 包住那次执行——start / stop / error 就是开始、结束、失败。
所以改成**消费那条观测**（`ObservationHandler<ToolCallingObservationContext>`），工具执行代码
一行不动，也不给任何 `ToolCallback` 包壳。

会话键从祖先观测上取：父链是"一串 advisor → `spring.ai.chat.client`"，那两层的 `Prompt` 上带着
`ToolContext`，里面有 `ContextKeys.CHAT_REF`。实测要穿 9 层 advisor 才到得了，且同一条观测会
start 两次（框架先 `start()` 再 `observe(...)`，observe 内部又 start），所以按观测去重。
等审批报成 `approval.pending` 而不是 `tool.finished · 失败`：红卡片不会让人想到"去批一下"。

## 代价

- 每条订阅占一个长连接（SSE），超时借 `stream-timeout` 那个数；到点关掉、客户端重连、重连之后
  重新对齐。这是"不在服务端维持一条永不超时的连接"的代价。
- 断线期间没人在看，token 照烧——ADR-0072 已认过，这里又认一次。
- 事件里没有 `runId` 之外的关联键，将来要支持"同会话排队"时得重新设计（现在明确不做排队）。

## 不做什么

- **不做 cursor 分页**：会话列表已经有了（`SessionQuery` 分页），逐轮那边还是一次给完。
  长会话首屏会越来越慢，这条是已知缺口，另开票。
- **不做 `Last-Event-ID` / 断点续传**：理由同上，token 增量不落库。
- **不做多端"接管"**：同一会话多连接只读同一份事件，不引入"谁在看"的租约。
- **不做排队**：一轮在跑时再提交就是 409，不排到后面（OpenClaw 有 queue，我们没有它的
  turn 状态机，硬做一个会变成两套真相）。
