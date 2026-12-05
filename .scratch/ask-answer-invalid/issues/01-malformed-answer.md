# 答复拆不开：那是"格式不对"，不是"没人答"

**Status:** resolved

**裁决：** [ADR-0074](../../../docs/adr/0074-malformed-answer-is-invalid.md)

**Blocked by:** —

## What to build

`QuestionGate#answer` 由 `boolean` 改成三态 `AnswerResult(ACCEPTED / MALFORMED / NOT_WAITING)`；
多题答复的行数对不上时，让模型看到 `status: "invalid"`（不是 `no_answer`），HTTP 回 `422` +
`ProblemDetail`，IM 侧回一句提示但**不当新的一轮**。

## 为什么

2026-12-04 抓包（`/tmp/probe/dumps`，p2 与 p7）：3 题给 1 行、4 题给 3 行，两次都回 `204`，
模型两次都收到 `{"status":"no_answer","note":"没人回答这个问题…"}`——**有人答了，只是格式没拆开，
模型却按"没人答"继续**，屏幕上看起来像模型不听话。

Spring AI 的对应物是 `ToolExecutionExceptionProcessor`（默认 `alwaysThrow=false`）：工具出错
不抛给调用方，作为一条工具结果回给模型。本仓库的 `AskUserTool#reject` 已是这个形状，
只是"答复拆不开"这条没走它。

## 改哪几处

| 文件 | 改动 |
| --- | --- |
| `QuestionGate` | `Outcome` 加 `INVALID` + `note`；`answer()` 返回 `AnswerResult` |
| `PendingQuestions` | `parse` 回带"期望/实收"的结果；拆不开 → `settle(invalid(note))` + `MALFORMED` |
| `AskUserTool#render` | `INVALID` 分支，沿用 `status:"invalid"` 的形状 |
| `HttpChatController#answer` | `ACCEPTED`→204、`MALFORMED`→422+`ProblemDetail`、`NOT_WAITING`→409 |
| `InboundDispatcher` | `MALFORMED` → 回提示语、仍 `consumed=true`；`NOT_WAITING` → 放行 |
| `AskUserQuestionTest` | 既有断言 `NO_ANSWER` 改成 `INVALID`（行为变了，不是为了让测试变绿） |

## TDD 用例清单

| 判什么行为 | 用例名 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 多题行数对不上 → 结局是 `INVALID` 且带"期望 2 题、收到 1 段" | `AskUserQuestionTest#wrongLineCountIsInvalidNotNoAnswer` | 结局仍是 `NO_ANSWER`，note 缺题数与段数 | ✅ |
| 单题随便一句话仍然算答了（不许过拒） | `AskUserQuestionTest#singleQuestionAnyTextIsStillAnswered` | 单题被按"格式不对"打回，人答什么都进不去 | ✅ |
| 答复的人不是提问的人 → `NOT_WAITING`，问题继续等 | `AskUserQuestionTest#answererMustMatchTheAsker` | 返回 `ACCEPTED`，别人的一句话把问题答掉 | ✅ |
| 模型看到的是 `status:"invalid"` 与那句 note | `AskUserQuestionTest#invalidOutcomeReachesTheModelAsInvalid` | 工具结果里写着 `no_answer` 或没有 note | ✅ |
| 拆不开 → HTTP `422` + `ProblemDetail` 的 `detail` 是那句 note | `HttpChatControllerTest#malformedAnswerIs422WithReason` | 回 `204`，调用方以为答上了 | ✅ |
| 没人在等 → 仍是 `409`（不许把 422 用在"没人等"上） | `HttpChatControllerTest#answerWithoutPendingQuestionIs409` | 两种情况都回 422，调用方分不出"格式错"和"没人等" | ✅ |
| IM：拆不开时回提示、且那句话不再开新一轮 | `InboundDispatchTest#malformedAnswerRepliesWithoutStartingANewTurn` | 回了"收到你的回答，接着做"或者又调了一次 Agent | ✅ |

**复核：** 2026-12-04 `AskUserQuestionTest` 13/13、`HttpChatControllerTest` 12/12、
`InboundDispatchTest` 22/22；`./scripts/verify.sh` 全绿（失败 0、错误 0、跳过 0，
core 84.9% / channel 78.9% / agent 70.3%）。

**反例都跑过**（改坏一处，只有对应那条红，改回即绿）：

| 改坏什么 | 红的样子 |
| --- | --- |
| `settle(Outcome.invalid(note))` 退回 `noAnswer()` | `expected: INVALID but was: NO_ANSWER` |
| `MALFORMED` 分支退回 `noContent()` | `expected: <422> but was: <204>` |
| IM 仍回 `ANSWER_RECEIVED_REPLY` | `expected: <[这轮有 2 个问题…]> but was: <[收到你的回答，接着做。]>` |

## 缺口

- 按 `id` 回填的结构化答复（OpenClaw 形状）不在本票：那要同时改 `/questions` 与 `/answer`
  两端契约，另开票。见 ADR-0074「不做什么」。
- 提问与答复进会话时间线（回看时看得见"问过什么、答了什么"）不在本票。
