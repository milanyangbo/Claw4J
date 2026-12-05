# 02: 工具事件进流（走框架自己的观测，不包 `ToolCallback`）

**What to build:** `tool.started` / `tool.finished` / `approval.pending` 三类事件发到票 01 的
`TurnEventSink`，**不改 `AgentPort` 契约**（ADR-0010 的依赖方向）。

**裁决：** [ADR-0073](../../../docs/adr/0073-session-event-stream.md) 裁决五；
入口换成框架观测是用户 2026-12-04 的裁决（「用官方的，功能受限就等升级，不要自己包装」）

**Blocked by:** 01

**Status:** resolved

## 为什么不是原来那条路（2026-12-04 改）

原票写的是「在 `MeteredToolCallback` 里顺手发一条」。用户否了：**包一层等于自己维护一份
"工具怎么跑"的实现**，框架升级后两条路会分叉。先查了官方有没有现成开关，结论是：

| 用户提的官方开关 | 2.0.2 里有没有 | 查法 |
| --- | --- | --- |
| `streamToolCallResponses` | **没有** | 把 `org.springframework.ai` 下 20 个 2.0.2 jar 全解包，`Grep` 一次不命中 |
| `internalToolExecutionEnabled` | **没有** | 同上；`ToolCallingChatOptions` 与 `ToolCallingAdvisor.Builder` 上都没有这个开关 |

官方在 2.0 把工具循环收进了 `ToolCallingAdvisor`，没有"交还给你自己跑"的开关。
但**它自己在 `DefaultToolCallingManager#executeToolCall` 里开了观测**：

```
ToolCallingObservationDocumentation.TOOL_CALL
    .observation(convention, DEFAULT_CONVENTION, () -> context, observationRegistry)
    .parentObservation(来自 reactor context 的 micrometer.observation)
    .observe(() -> 真正执行那次工具)
```

`observe(Supplier)` 保证了 start / stop / error 就是"开始 / 结束 / 失败"，
所以消费它的 `ObservationHandler` 拿到的东西与包一层等价，而**我们一行工具执行代码都没碰**。
这是 Micrometer 与 Spring AI 都承诺的公开契约（它自己的 span 和指标也建在上面）。

## 已经落了什么（`ToolEventObservationHandler`，channel 模块）

1. 实现 `ObservationHandler<ToolCallingObservationContext>`，`onStart` 发 `tool.started`（带工具名），
   `onStop` 发 `tool.finished`（工具名 · 耗时，失败时多一个「· 失败」），`onError` 只做标记。
2. **会话键从祖先观测上取**：工具观测的父是那次模型调用（`ModelObservationContext`），
   它的 `getRequest()` 是这一轮的 `Prompt`，而 `Prompt` 的 options 上带着 `ToolContext`，
   里面就有 `ContextKeys.CHAT_REF`（`PromptComposer` 第 236 行写的，与工具看到的是同一份）。
   链上没带就**不发**，也不猜一个会话出来。
3. 装配在 `HttpChannelAutoConfiguration#toolEventObservationHandler`：往 `ObservationRegistry` 上
   挂一个 handler；没有注册表时留一句 WARN（否则页面上"永远没有工具卡片"与"本来就没调工具"
   长得一模一样）。
4. 事件里**没有参数、没有输出**——与审计的 `metadata_only` 同一条规矩（见下第 6 条）。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 成功：成对出现，且落在对的会话上 | `ToolEventObservationHandlerTest#toolRunBecomesStartedAndFinishedOnTheCallersSession` | 一条都收不到 | ✅ |
| 链上没会话：不发、不猜 | `#noSessionOnTheChainMeansNoEvent` | 发了一条 `chatId=null` 的 | ✅ |
| 失败：也发 finished 且标失败 | `#throwingToolIsMarkedFailed` | 卡片永远停在 started | ✅ |
| 审批挂起→`approval.pending`（不是失败） | `ToolEventObservationHandlerTest#waitingForApprovalIsNotAFailure` | 报成 `tool.finished · 失败`，红卡片不会让人想到去批 | ✅ |
| 同一条观测 start 两次只发一对 | `#sameObservationStartedTwiceEmitsOnce` | 每次工具出两张一样的卡 | ✅ |
| 父链隔 9 层 advisor 仍找得到会话 | `#sessionIsFoundThroughTheAdvisorChain` | 事件全丢（2026-12-04 实跑就是这样） | ✅ |
| 模型观测那一层也认 | `#sessionIsAlsoFoundOnTheChatModelLevel` | 非流式那一轮丢事件 | ✅ |

## 实跑（2026-12-04，沙箱开着）

`/api/chat/events` 上看到的：

| 场景 | 事件 |
| --- | --- |
| 让模型直接跑容器里的脚本 | `tool.started Bash` → `tool.finished Bash · 157ms`，正文里就是脚本那张按城市的表（118 / 206,483.00） |
| 让它跑一条不在白名单里的命令 | `tool.started Bash` → `approval.pending Bash · 等你批`（不再报"失败"） |
| 批准之后 | `audit_event` 里 `Bash started → succeeded`，命令确实在容器里跑了 |

**复核：2026-12-04 `./mvnw -o -pl claw4j-agent -am -Dtest=ToolEventObservationHandlerTest test`（7/7 绿）+ `./scripts/verify.sh`（失败/错误/跳过 0）**

## 不做

- **审批结果回灌对话**不属于这张票：那是"批准后重放出来的输出要不要变成一条消息"，
  与事件流无关（ADR-0052/0053 那条线）。
