Status: proposed

# 一个会话的事件流：刷新之后还看得见这一轮

| 票 | 事 | 依赖 | 状态 |
| --- | --- | --- | --- |
| 01 | 会话事件总线 + 非阻塞 `send` + SSE `events` | — | resolved |
| 02 | 工具事件进流（走框架观测，不包 `ToolCallback`） | 01 | resolved |
| 03 | 演示页 `/demo/`：历史 + 订阅 + 重连 + 工具卡片 | 01、02 | in_progress |
| 04 | 按 sandbox 开、quota 开的约束重写 `README-demonstration.md` | 03 | pending |
| 05 | 沙箱里让模型知道自己在 `/workspace`（文件工具的根接到库的 `workspace()`） | — | resolved |

## Problem Statement

现在能流式，但流是**这一次请求的**。`POST /api/chat/stream` 一断，除了"任务还在跑"（ADR-0072），
客户端没有任何入口再看这一轮：增量只在连接里走过一遍，`ai_session_event` 只有落定的
user / assistant 两行，工具调用一行都没有。所以长任务（查资料 → 写代码 → 修复，十几分钟）
演不出来，刷新一下就只能等结论。

三处缺口，按严重程度排：

1. **没有会话级的事件入口**。一轮跑在 `chatId` 上，但对外只有 `POST` 的响应体这一个出口。
   同一会话的第二个连接接不上正在跑的那一轮。
2. **过程事件不进流**。`AgentPort#stream` 只回调文本块；工具开始/结束、审批挂起、run 起止都不在流里，
   `ai_session_event` 也没有 TOOL 行（ADR-0072 的字段表写了 TOOL 取值，实际没写过）。
   前端因此只能显示"字在动"，显示不出"它在查资料 / 在跑脚本 / 在等人批"。
3. **客户端不知道 `runId`**。`/api/chat` 会回 `executionId`，`/stream` 不回。要订阅某一轮，
   得先有它的编号。

## 对照 OpenClaw（2026-12-04 复查过一遍）

第二版。上一版只看了 `chat.send` 非阻塞这一条，复查 `docs.openclaw.ai/web/control-ui` 之后
补了五条它真的有、而我漏掉的行为。

| 机制 | 它怎么做（出处：Control UI / Streaming） | 我们改前 | 本轮 |
| --- | --- | --- | --- |
| 提交与观察分开 | `chat.send` 立即确认 `{runId, status:"started"}`，回答走会话事件；重发同一 `idempotencyKey` 返回 `in_flight` / `ok` | `/stream` 用响应体当流 | 补：`/send` 202 + 事件流 |
| 首屏与翻页 | 首屏只给最近的一小段，向上翻页靠 cursor，读失败有一分钟恢复预算 | `GET /sessions/{id}/messages` 一次给完 | **不补**，记为缺口 |
| 订阅的粒度 | 选中会话与待发箱各持独立订阅；侧栏靠 session events 刷新 | 无订阅 | 补：按会话订阅（票 01） |
| 断线 | 只显示重连中，**不自动重放写操作**；重启期连 bootstrap 读一起暂停 | 断线即失联 | 补：重连靠快照对齐 |
| 工具活动怎么显示 | 连续调用合并成一份可展开的日志，跑完折叠成"做了多久 · 几次失败" | 无 | 补：票 02 发事件，票 03 折叠 |
| 工具进度写什么 | 只用网关明确公开的文本，不用参数推导、不用原始输出 | 审计里只有摘要 | 已对齐：事件不带参数与输出 |
| working 状态 | 独立状态（执行 / 启动 / 审批），带计时；首个增量或首个工具替换启动态 | 无 | 补：快照带阶段与开始时刻 |
| 流式文本的位置 | 停在 run 底部，落定后才进 transcript 的位置 | 落定才有一整段 | 天然对齐（不存增量） |
| 中止 | `chat.abort` 按 `sessionKey` 停掉活动 run | 只有超时取消 | 补：`/abort`（票 01） |

**照它的形状，不照它的传输**：它用 WS，我们用 SSE（已有，够用）。要点是"流是会话的，不是请求的"。

**复查得出的两条结论**：

1. 上一版把 `runId` 当成前端必需品是错的。它一个会话同一时刻只跑一个 run，前端靠"当前有没有
   活动 run"就能渲染；`executionId` 只在收尾事件里带出来对账。所以 `/send` 不用从 Agent 侧
   拿编号回来，也就不必改 `AgentPort`。
2. `cursor` 分页是它认真做了、我们没做的一环。长任务会话越长首屏越慢，这条不计入本轮，
   但要在票 03 的页面里按"先给最后 N 条"处理，别等它变成问题。

## Solution

1. **提交与观察分开**。新增 `POST /api/chat/send`：立刻回 `{runId, chatId, status}`，任务在后台跑。
   原来的 `/api/chat`、`/api/chat/stream` 不动（curl 演示与既有用例继续走它们）。
2. **会话级事件流**。`GET /api/chat/events?chatId=...`（SSE）订阅这个会话：`run.started` /
   `text.delta` / `tool.started` / `tool.finished` / `approval.pending` / `run.finished` / `run.failed`。
   多个连接各自收到同一份；一个会话下同一时刻只允许一个 run（多了直接拒，与 CLI 的忙判断同口径）。
3. **历史仍然只有一份**：`GET /api/sessions/{id}/messages` 读 `ai_session_event`。事件流不落库，
   它是观察窗口，不是第二份真相。
4. **重连不补发已经过去的增量**（与 OpenClaw 同形）：连上来先收一条 `run.snapshot`（当前 runId、
   状态、已经发生过的工具卡片摘要），之后只推新事件。断线期间丢掉的文本不补——要补就得把每个
   token 写库，量级不对（这一条 ADR-0072 已经判过，不翻案）。
5. **前端一个单文件页**：`/demo/`（`claw4j-app` 的 static），左历史右事件，断线自动重连。

## 票的位置

票面在 `issues/`，裁决在 [ADR-0073](../../docs/adr/0073-session-event-stream.md)。
上面那张表是总览，状态与每张票的 `**Status:**` 是同一个词。

## 不做什么

- **不做 token 级补发 / `Last-Event-ID` 续传**。理由同上：要么每 token 落库，要么"续上之后前半句没了"。
  `run.snapshot` 只补状态与工具卡片，不补文本。
- **不新建轮事件表**。ADR-0029 裁决三、ADR-0072 裁决一都不翻。事件流在内存里，进程重启就空。
- **不改 `AgentPort` 契约**。文本块仍然走 `Consumer<OutboundMessage>`；工具事件从装饰器旁路，
  这样换通道不用碰 agent（ADR-0010 的依赖方向）。
- **不做多端"接管"语义**：同一会话多连接只读同一份事件，不引入"谁在看"的租约。
