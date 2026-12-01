# 票 02：工具失败按种类回灌模型

**裁决**：ADR-0058（`docs/adr/0058-dependency-failures-visible-to-model.md`）
**Status:** resolved

## 现状（要改的就是这几行）

- `ToolCallBudget.toolCallingManager(...)` 是我们自己按 builder 拼的，配了 `observationRegistry` /
  `maxCallsPerTool` / `maxTotalToolCalls` / `onLimitExceeded` / `toolCallbackResolver` /
  `resolutionFallbackEnabled`，**唯独没配 `toolExecutionExceptionProcessor`**。
- 于是走框架默认那个（`DefaultToolExecutionExceptionProcessor`）：把异常的 `getMessage()` 当工具结果
  返回。模型看到一句人话，分不出超时、被拦、还是参数错。
- 我们这一侧只做了两件事：`MeteredToolCallback.markFailure` 把异常类名写进观测上下文（span 才不显示
  成 OK），以及 `TOOL_CALLS` counter 的 `outcome`（ok / blocked / error）。**聚合不出失败原因**。

## 做完的样子

1. `ToolFailureCode`（`core.tool.failure`）：`tool_timed_out` / `tool_cancelled` / `tool_blocked` /
   `tool_failed`，每个带一个 `retryable`。**取值与 `AuditErrorCode` 逐字相同**——同一件事在流水里
   叫一个名、在模型眼前叫另一个名，事后对不上。
2. `ToolFailure`：异常 → 码 + 脱敏截断后的说明 + 能否重试。判定顺序是**超时优先于取消**
   （中断常被包在 IO 里，边走边判会把超时记成取消）。输出
   `{"code":"…","retryable":true|false,"message":"…"}`。
3. `ExplicitToolFailureProcessor`：接框架的 `ToolExecutionExceptionProcessor`；
   `ApprovalPendingStop` **原样透传**（那是"在等人批"，不是失败，文案由审批侧写好）。
4. `ToolCallBudget` 把处理器塞进 builder（缝本来就在）。
5. `TOOL_CALLS` counter 加 `reason` 标签（成功写 `none`，保证同一指标下所有序列标签集一致）。

## TDD 用例清单

| 判什么 | 用例 | 状态 |
| --- | --- | --- |
| 超时：`tool_timed_out` 且可重试 | `ToolFailureTest#timeoutIsRetryable` | ✅ |
| 超时包在 IO 里也算超时 | `ToolFailureTest#nestedTimeoutWinsOverIo` | ✅ |
| 被打断/取消：`tool_cancelled`，可重试 | `ToolFailureTest#cancellationIsRetryable` | ✅ |
| 被策略拦下：`tool_blocked`，不可重试，并明说别原样重试 | `ToolFailureTest#blockedIsNotRetryable` | ✅ |
| 未知异常：`tool_failed`，不给可重试 | `ToolFailureTest#unknownFallsBackToFailed` | ✅ |
| 没有异常对象也不许空着 | `ToolFailureTest#nullFailureIsStillAFailure` | ✅ |
| 文本先脱敏再截断，引号换行都转义 | `ToolFailureTest#modelTextIsMaskedAndEscaped` | ✅ |
| 过长的原因截断到 300 字以内 | `ToolFailureTest#longMessagesAreTruncated` | ✅ |
| 处理器：普通异常回 `tool_failed` | `ToolFailureTest#processorCarriesTheCode` | ✅ |
| 处理器：超时回 `tool_timed_out` | `ToolFailureTest#processorCarriesTimeout` | ✅ |
| 处理器：等审批原样透传，不包一层 | `ToolFailureTest#pendingApprovalIsPassedThrough` | ✅ |
| 处理器：入参为 null 也不抛 | `ToolFailureTest#processorTakesNull` | ✅ |
| counter 带 `reason` 标签 | `ObservabilityTest#wrapperPreservesToolExecutionException` | ✅ |
| 词表与审计逐字一致 | `ToolFailureVocabularyTest#codesMatchTheAuditVocabulary` | ✅ |

## 缺口

- **词表有两份**（core 的 `ToolFailureCode` 与 governance 的 `AuditErrorCode`）：分层的代价，
  一致性由 `ToolFailureVocabularyTest` 扫字符串钉住。真要合成一份，得先把 `RunOutcome` 挪进 core。
- **超时判定与 `RunOutcome` 同形但各写一份**：一个是审计口径（映射到 `AuditStatus`/`AuditErrorCode`），
  一个是给模型的措辞。合并同上，要动 `RunOutcome` 的落点，不塞进这一票。
- **`retryable=false` 不是刹车**：它只是一句话，模型仍可能重试。真正的止损仍是 `ToolCallBudget`
  的次数上限与审批闸。
- 端到端（"连超两次之后模型不再重试")没写：那是模型行为，单测只能保证它拿到的结果里带
  `retryable:false`，不能保证它照做。

## 复核

复核：2026-12-01 `./scripts/verify.sh` —— 13 个模块 BUILD SUCCESS，失败 0 / 错误 0 / 跳过 0；
`claw4j-core` 30 个测试文件（上限 30）、`claw4j-toolaccess` 覆盖率 70.3%。
