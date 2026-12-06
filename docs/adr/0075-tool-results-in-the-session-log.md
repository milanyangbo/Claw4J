# ADR-0075：工具结果落进会话日志，凭证在工具出口去掉

**日期**：2026-12-06
**状态**：accepted

## 背景

会话日志今天只有半条轨迹：工具调用在（它是模型响应的一部分），工具结果不在（它是下一次请求的
一部分）。演示库实测：带 `tool_call` 的 `ASSISTANT` 28 条，`TOOL` 22 条全是
`No result was recorded for this tool call.`。

两处成因，必须分开看：

1. **只读工具（同一轮内执行）**：结果确实一条都没落。`SessionMemoryAdvisor` 的契约是"工具结果
   永远落库"（`shouldPersist` 对 `ToolResponseMessage` 与带 `tool_calls` 的 `AssistantMessage`
   一律 true，绕开 `MessageFilter`），但我们的 order 把它放在工具循环外面
   （`SESSION_MEMORY = GUARD + 1`，`TOOL_LOOP = HIGHEST + 300`）。
2. **要审批的写操作**：结果在日志里，但形式是合成 user 消息
   （`ApprovalNotes#executedNote`：`[已执行] 工具 X 已经跑完了…精确结果：…`），框架的 `TOOL` 行
   只是 `answerUnansweredCalls` 补的占位符。这是我们"审批登记 + 唤醒、执行放到下一轮"的直接后果。

这一份只解决第 1 条；第 2 条是审批模型自带的形状，不改。

## 对照

### OpenClaw（`docs.openclaw.ai`，2026-12-06 复查）

| 它 | 出处 | 我们 |
| --- | --- | --- |
| transcript 存 `user / assistant / toolResult` 原文；软截断与硬清空只作用于给模型的投影 | `reference/session-management-compaction/schema`、`concepts/session-pruning` | 只读工具的结果不落 |
| 审计账本与 transcript 分开，账本"绝不存内容" | `cli/audit` | 已一致（`args_digest`） |
| 工具参数、工具结果、会话转录**不做 secret masking**；脱敏只在日志扩散时做 | `gateway/logging` | 回答出站已脱敏，工具结果没有 |

### Spring AI 2.1（源码，`spring-ai-session` / `spring-ai-session-advisor`）

| 事实 | 出处 |
| --- | --- |
| 记忆 advisor **默认在工具循环里**、每轮一次（`DEFAULT_ORDER = HIGHEST + 1000`），"from the second round on the loop's prompt carries the turn so far, and only the history before it is prepended" | `SessionMemoryAdvisor` 类注释 |
| 每轮还要跑的 advisor：order 比记忆小 → 在记忆外面；比它大 → 在它里面 | `SessionMemoryAdvisor.DEFAULT_ORDER` 注释 |
| 一轮的边界归 `SessionTurnAdvisor`（`DEFAULT_ORDER = HIGHEST + 200`，在循环外，管补占位符与压缩） | `SessionTurnAdvisor` |
| 写侧唯一可塑面是 `MessageFilter`：只有 boolean，且工具调用/结果**不受它管** | `MessageFilter` 注释 |
| 读侧只有 `EventFilter`：按窗口/类型筛，不能改内容 | `EventFilter` |
| 两个包里没有 `redact / mask / sanitize` 任何一处；骨架假设"存下的就是模型看到的那份" | 全源码 |

最后一条是关键：**框架没有"归档视图"这一层**（OpenClaw 有：磁盘 transcript + 给模型的投影）。
所以"给模型看原文、库里存脱敏"在 Spring AI 里表达不出来；写库时改内容还会破坏
`PromptHistory.sameContent` 的内容比对，让整段历史被重复拼进提示词。

## 裁决

### 一、记忆 advisor 进循环，顺序用框架的值

`SESSION_MEMORY = SessionMemoryAdvisor.DEFAULT_ORDER`（`HIGHEST + 1000`）；`SESSION_TURN` 回到
循环外（`GUARD + 1`）。其余外层 advisor 的相对关系不变，只是不再从 `SESSION_MEMORY` 推。

### 二、凭证在工具出口去掉

落点是 `UntrustedToolCallback.Sanitizing`——它已经包着**所有**工具（`Read` / `Bash` / MCP 都在内），
也是框架里唯一"所有工具结果都经过一次"的位置。在这里掩码 `Authorization` / `Bearer`、PEM 块、
厂商密钥前缀、密码字段、带凭据的 URL。

好处是三处同时干净：模型看不到、会话库看不到、`raw` 档的 SSE 事件也看不到。
业务数据（金额、客户名、台账行、文件正文）一律不动。

### 三、撤掉"回答入库前打码"

回答在库里存原文，出站仍过 `PiiRedactionAdvisor`。理由是上一条的推论：写库前改内容会让
`PromptHistory` 认不出重叠。改的是 `AdvisorOrder#SESSION_MEMORY` 的注释与保护口径：
库内原文靠 **owner 隔离 + 保留期 + 访问控制**，不再靠"早就打过码"。

### 四、压缩窗口用框架默认，并显式暴露成配置

`CompactionWindow.lastEvents(20)`——框架自己的 `DEFAULT_WINDOW`。20 不是拍的。
新增 `claw4j.advisor.session.events-to-keep` 在 yml 里显式写一行（默认 20），下限仍是 3
（框架 `overlapSize` 默认 2 必须小于保留数）。

**注意口径变成了按事件数**：一条事件 = 一条消息。以前一轮 1–2 条，20 条约 10 轮；落库后一轮可能
4–9 条，20 条约 2–3 轮。这个含义变化写进 yml 注释，不在这一轮改数值。

## 代价

- **每轮两次会话库访问**：`findOrCreate` + `getEvents`。一轮 10 个工具轮就是 20 次。框架形状如此。
- **压缩被工具结果顶到更早触发**：`TokenCountTrigger` 数 token，工具结果是 token 大户。
- **压缩边界可能把 `tool_call` 与它的结果切开**：官方读侧会丢孤儿（"A tool call or tool result
  left without its counterpart is kept out of the prompt"）。不报错，静默少一对——这是压缩的已知代价。
- **缓存命中那一轮不进会话记录**：语义缓存（`HIGHEST + 250`）在循环外、记忆在循环内，命中时
  记忆不跑。与框架默认同形，写进注释。
- **库内回答是原文**（含 PII）：见裁决三。

## 不做什么

- **不做"读时截断"**：框架没有投影层，读时改内容同样会破坏内容比对。要省 context 只能在工具出口
  截，那会削掉模型看得到的内容——这一轮不做，等真出现大结果再说。
- **不做两份**（原文 + 脱敏视图）：那等于自建一层投影，框架里没有对应物。
- **不改审批链**：写操作的结果继续以 `[已执行]` 合成消息交付。
- **不动 `visibility`**：那一件事在 ADR-0074。
