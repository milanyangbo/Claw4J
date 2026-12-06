# 02 会话日志只有半条轨迹：调用在，结果不在

**Status:** resolved

**裁决来源：** `docs/adr/0075-tool-results-in-the-session-log.md`（accepted，2026-12-06）。
用户裁决链：① 凭证在写入前丢弃，写死；② 走官方形状（记忆 advisor 进循环）；③ 压缩窗口取官方默认
`lastEvents(20)`，并显式暴露成配置。

## 问题

演示库当场查到的形状（`claw4j_demo`）：

| 查什么 | 数量 |
| --- | --- |
| `ASSISTANT` 里带 `tool_call` part 的消息 | 28 |
| `TOOL` 行 | 22，内容全是 `No result was recorded for this tool call.` |
| 真实的 `tool_result` 正文 | 0 |

两处成因分开看：

1. **只读工具（同一轮内执行）结果一条都没落**。`SessionMemoryAdvisor` 的契约是"工具结果永远落库"
   （`shouldPersist` 对 `ToolResponseMessage` 与带 `tool_calls` 的 `AssistantMessage` 一律 true，
   绕开 `MessageFilter`），但我们的 order 把它放在循环外：`SESSION_MEMORY = GUARD + 1`，
   `TOOL_LOOP = HIGHEST + 300`。于是**调用能进（它是响应的一个 generation），结果进不了
   （它是下一次请求的一部分）**。框架默认相反：`SessionMemoryAdvisor.DEFAULT_ORDER = HIGHEST + 1000`。
2. **要审批的写操作，结果在日志里**，形式是 `ApprovalNotes#executedNote` 的合成 user 消息
   （`[已执行] 工具 X 已经跑完了…精确结果：…`），`TOOL` 行只是 `answerUnansweredCalls` 补的占位符。
   这是审批模型的形状，不改。

## 做什么

1. **记忆 advisor 进循环**：`AdvisorOrder.SESSION_MEMORY = SessionMemoryAdvisor.DEFAULT_ORDER`
   （`HIGHEST + 1000`）；`SESSION_TURN` 回到循环外（`GUARD + 1`）；`AGENT_CONTEXT` 起的整条外层链
   从 `SESSION_TURN` 推，不再从 `SESSION_MEMORY` 推。`PII_REDACTION`（`HIGHEST + 200`）、
   `SEMANTIC_CACHE`（`+250`）、`TOOL_LOOP`（`+300`）三个数不动。
2. **凭证在工具出口掩码**：`UntrustedToolCallback.Sanitizing#clean`——它已经包着所有工具，是唯一
   "所有结果都经过一次"的位置。掩码 `Authorization` / `Bearer`、PEM 块、厂商密钥前缀、密码字段、
   带凭据的 URL；业务数据不动。三处同时干净：模型、会话库、`raw` 档 SSE。
3. **撤掉"回答入库前打码"**：`AdvisorOrder#SESSION_MEMORY` 的注释改成"库内原文，出站打码"，
   保护口径改成 owner 隔离 + 保留期 + 访问控制。
4. **压缩窗口显式配置**：`claw4j.advisor.session.events-to-keep: 20` 写进 `application.yml`
   并注释两句——默认值就是框架的 `CompactionWindow.DEFAULT_WINDOW`；口径按**事件数**算，
   工具轮会让"20 条"从约 10 轮缩到 2–3 轮。

## 不做什么

- **不做读时截断**：框架没有投影层，读时改内容会破坏 `PromptHistory.sameContent` 的内容比对，
  整段历史会被重复拼进提示词。
- **不做两份**（原文 + 脱敏视图）：等于自建投影层。
- **不换 `tokenBudget`**：用户 2026-12-06 定"官方建议或默认就多少"，即 `lastEvents(20)`。
- **不改审批链**：写操作的结果继续以 `[已执行]` 合成消息交付。

## TDD 用例清单

| 判什么行为 | 用例 | 先红的样子 | 结论 |
| --- | --- | --- | --- |
| 一轮只读工具之后，库里有真实的工具结果，且调用排在结果之前 | `SessionMemoryTest`：`toolResultIsStoredWhenTheLoopCompletes` | `tool_result` 仍只有占位符；或结果先落、调用后落（读侧当孤儿丢掉） | ✅ |
| 结果含凭证时被掩码，业务数据不动 | `CredentialScrubberTest`：`masksAuthorizationAndKeepsBusinessNumbers` | 原文入库 | ✅ |
| 净化器把凭证一起带走（所有工具都过它） | `UntrustedToolCallbackTest`：`sanitizingAlsoScrubsCredentials` | 只清特殊 token | ✅ |
| 记忆 advisor 在循环里、轮次 advisor 在循环外 | `ApplicationAssemblyTest`：`memoryRunsInsideTheToolLoop` | 记忆仍在 `GUARD + 1` | ✅ |
| 缓存命中那一轮仍能回答（记录不落是已知代价） | `SemanticCacheTest`：`secondTimeDoesNotCallTheModel`（已有用例保持绿） | 挪位后命中路径断了 | ✅ |
| 回答在库里可读（撤掉入库打码后的形状） | `SessionMemoryTest`：`assistantAnswerIsStoredVerbatim` | 断言仍要求库里是掩码 | ✅ |
| 保留窗口小于下限 → 启动失败并点名配置键 | `SessionMemoryTest`：`eventsToKeepBelowTheFloorFailsAtStartup` | 静默夹到 3，`eventsToKeep()` 返回 3 | ✅ |

## 先红的样子怎么造

第 1 条用 `SessionMemoryTest` 现成的假模型：让它第一轮调一个只读工具、第二轮作答，然后直接读
`ai_session_event`。当前形状下 `TOOL` 行只有占位符，断言必然红；顺序断言同在这一条里——结果落库之前
是"一条都没有"，两个下标都是 -1，`isGreaterThan` 同样红。

第 7 条不需要跑整轮：直接 `new SessionMemoryProperties(..., eventsToKeep = 2, ...)`，
夹逼版本返回 3、不抛，断言就红在"没有抛"这一句。

复核：2026-12-06 `./mvnw -o -pl claw4j-core,claw4j-agent -am test -Dtest=SessionMemoryTest,SemanticCacheTest,CredentialScrubberTest,UntrustedToolCallbackTest`
→ 36 条全绿（`SessionMemoryTest` 26 / `SemanticCacheTest` 10）；另 `ApplicationAssemblyTest#memoryRunsInsideTheToolLoop`
单跑绿，8080 实跑一轮 Glob 之后 `seq 177` 的 `TOOL` 是 10562 字节真结果。

## 落地

1. **实跑确证**（演示实例 8080 + `claw4j_demo`，一轮「用 Glob 列出 examples 下的 .md」）：
   `seq 175` USER、`seq 176` ASSISTANT 带 `tool_call`、`seq 177` `TOOL` 的 `tool_result` 正文
   **10562 字节**（真实文件清单）、`seq 178` 回答"共 132 个文件"。同表 `TOOL` 共 23 条：
   22 条是改动前的占位符、1 条是这次的真结果——**历史没有回填**，会话日志只记录发生过的事。
2. **一处判据要更正**：本票开头写的"真实的 `tool_result` 正文 0 条"只对只读工具成立。写操作的结果
   一直在，形式是 `[已执行] 工具 X 已经跑完了…` 的合成 user 消息（`ApprovalNotes#executedNote`）。
   缺的是**同一轮内执行、不经过审批**的那一类。
3. `events-to-keep` 的越界处理原来是 `Math.max(eventsToKeep, 3)`——**静默夹逼**，与验收第 5 条
   （"被下限挡下来并点名配置键"）不符，也违反仓库的配置七条第 3 条。已改成绑定期抛
   `IllegalArgumentException`，消息点名键与下限；等于下限（3）仍是合法值。
4. 测试侧顺带修了一处夹具：`SessionMemoryTest#port()` 原来把记忆挂在 `HIGHEST_PRECEDENCE`
   （正是坏掉的形状），改成与生产同形的默认 order——否则这套用例永远验不到本轮改动。

## 验收

1. `./scripts/verify.sh` 绿；
2. 真跑一轮只读工具（Glob / Read）：库里出现真实的 `tool_result`，且第二轮回答引用了它；
3. 真跑一轮审批写操作：那一轮仍是占位符，执行结果仍在 `[已执行]` 合成消息里；
4. 凭证用例与业务数据用例同时绿；`raw` 档 SSE 也看不到凭证；
5. yml 里 `events-to-keep: 20` 在，改小到 2 会被下限挡下来并点名配置键。
