# 票 02：工具失败按种类回灌模型

**裁决**：ADR-0058（`docs/adr/0058-dependency-failures-visible-to-model.md`）
**Status:** open

## 现状（要改的就是这几行）

- `ToolCallBudget.toolCallingManager(...)` 是我们自己按 builder 拼的：`observationRegistry` /
  `maxCallsPerTool` / `maxTotalToolCalls` / `onLimitExceeded` / `toolCallbackResolver` /
  `resolutionFallbackEnabled` 都配了，**唯独没配 `toolExecutionExceptionProcessor`**。
- 于是走框架默认的那个（`DefaultToolExecutionExceptionProcessor`，`alwaysThrow=false`）：
  它把异常的 `getMessage()` 当工具结果返回。模型看到一句人话，不知道这是超时、被拦、还是业务拒绝，
  也就无从判断"该等一会儿再试""该换个说法"还是"别试了"。
- 我们这一侧只做了两件事：`MeteredToolCallback.markFailure` 把异常类名写进观测上下文（span 才不显示成 OK），
  以及 `TOOL_CALLS` counter 的 `outcome` 标签。**聚合不出失败原因**。

## 要做的事

1. 写 `ExplicitToolFailureProcessor implements ToolExecutionExceptionProcessor`，按异常映射到已有的
   `AuditErrorCode` 词表（`tool_timeout` / `tool_blocked` / `tool_failed`），输出
   `{"code": "...", "message": "...", "retryable": true|false}` 的文本结果。
   映射复用 `RunOutcome.of(Throwable)` 那套判定（超时优先于取消、IO 归取消），不另造一套词。
2. `retryable` 的判据：超时 → true（等一会儿）；被拦/无权限 → false（换说法或要权限）；
   未知 → false（不确定时别让它自己重试，重试是静默错误的主要来源）。
3. `message` 先脱敏（`text.PiiRedactor`）再截断——异常消息里经常带着路径、SQL、甚至密钥片段。
4. 在 `ToolCallBudget.toolCallingManager(...)` 里把处理器塞进 builder（缝已经在了）。
5. `TOOL_CALLS` counter 补 `reason` 标签（取值就是那三个码，枚举，基数可控）。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 超时：结果里有 `tool_timeout` 且 `retryable=true` | `ExplicitToolFailureProcessorTest#timeoutIsRetryable` | 现在返回的是异常消息原文，没有码 | ❌ |
| 被拦（审批拒绝/无权限）：`retryable=false`，并给出"别再试同一个调用" | `ExplicitToolFailureProcessorTest#blockedIsNotRetryable` | 同上 | ❌ |
| 未知异常：落到 `tool_failed`，不猜可重试 | `ExplicitToolFailureProcessorTest#unknownFallsBackToToolFailed` | 同上 | ❌ |
| 消息先脱敏再截断：手机号/长文本不进结果 | `ExplicitToolFailureProcessorTest#messageIsMaskedAndTruncated` | 现在原文照搬 | ❌ |
| 超时判定复用 `RunOutcome`：包在 IO 里的超时算超时 | `ExplicitToolFailureProcessorTest#nestedTimeoutWinsOverIo` | 无此判定 | ❌ |
| 失败时 counter 带 `reason` 标签 | `MeteredToolCallbackTest#failureCarriesReasonLabel` | 现在只有 `outcome` | ❌ |
| 端到端：工具连续两次超时，模型被告知别再重试同一调用 | `ToolFailureVisibleToModelTest#timeoutsTellTheModelNotToRetry` | 现在模型看不到可判别的失败 | ❌ |

## 缺口

- **会改既有断言**：`ToolCallBudget` 与几个工具用例里"结果是异常消息"的断言要一起改；
  这是本票唯一的破坏面，实施时先跑一遍 `./mvnw -o -pl claw4j-agent,claw4j-toolaccess,claw4j-app test` 摸清范围。
- **审批拒绝那条链不要重复包**：`ApprovalRequiredToolCallback` 已经给出"被拒"的文案，
  处理器要能认出它（`ApprovalPendingStop` / 已知的拒绝异常）并原样透传，否则同一个失败会有两种说法。
- **`retryable=false` 不等于"不重试"**：它只是一句话，模型仍可能重试。真正的止损仍是
  `ToolCallBudget` 的次数上限与审批闸。
- 框架若改 `ToolExecutionExceptionProcessor` 的签名，这条缝要跟（现在只有 `process(Throwable)` 一个方法）。
