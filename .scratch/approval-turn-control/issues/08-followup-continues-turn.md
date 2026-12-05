# 票 08：批准之后的唤醒消息要接着把这一轮做完

**Status:** resolved

**裁决来源：** 延伸 ADR-0053 裁决 2（"批准后由框架执行，再把真实结果叫醒模型"）。
不新增契约、不改表：只改那一句叫醒文案。

## 一句话

叫醒模型的目的是让它**接着把这一轮做完**，不是让它答完收工。
现在那句末文是"按这个结果如实回答用户"，模型读到"这是最后一问"，于是一汇报就结束。

## 事实

- 文案在 `ApprovalNotes#executedNote`（`claw4j-governance/.../approval/ApprovalNotes.java:66`）：
  「…按这个结果如实回答用户；失败了就说清哪儿失败，不要重试。」
  它的注释说这是"照 OpenClaw 的 follow-up 口径"。前半句（说清做完、别重跑、给精确结果）确实是；
  末句不是——OpenClaw 的 follow-up 是**继续**，让模型接着调工具，不是让它报告。
- 2026-12-04 第 11 次实跑（`.scratch/demo-reconcile`）的证据：
  13 次工具调用、1 次审批（登记台账那条，该批的），批准之后 `agent.run.started(729)` →
  `agent.run.finished(730)`，只产出一段汇报（会话 seq 125），此后再无一次工具调用。
  同一轮里还欠两件：给客户的说明（`Write`）、挂每月作业（`schedule_task`）+ 写记忆。
- 这一句话与"待批即截断本轮"（ADR-0053 裁决 1）叠加之后，长任务被切成两段：
  前半段被截断，后半段被这句话收尾，中间那段任务就没人做了。

## 方案

改 `executedNote` 的末句：

```
接着把这轮还没做完的做完；已经做完的步骤不要重做，全部做完再回答用户。
```

保留"不要再跑一次"与"精确结果"两句——`JdbcApprovalsTest` 现在钉着它们，且缺了模型会重跑同一件事。
`failedNote` 同样要允许继续，但不许重试这一件：

```
这一件没成，向用户说明；别的该做的继续做，不要自己重复发起这一件。
```

**不改**：`ApprovalPendingStop#text`（截断那句，它的职责是"停下并告知编号"）、`deniedNote`
（被拒绝时该收尾）、`executedText`（回给操作者的那句）。

## TDD 用例清单

| 判什么行为 | 用例名 | 先红的样子 |
| --- | --- | --- |
| 叫醒文案要求接着做，不以"如实回答"收尾 | `JdbcApprovalsTest#theWakeUpMessageAsksToContinueTheTurn` ✅ | 现状末句是"如实回答用户"，断言"含『接着』且不含『如实回答』"红 |
| "不要再跑一次"与"接着做"同时存在 | 同上（第二条断言）✅ | 只改末句、删掉"不要再跑一次"时红 |
| 批准后执行失败：说明失败，但其余步骤可继续 | `JdbcApprovalsTest#failedExecutionIsReportedNotSwallowed` ✅ | 现状文案只让它说明，断言"含『继续』"红 |
| 待批截断那句不变（回归） | `JdbcApprovalsTest#allowOnceRunsTheFrozenPlanAndWakesTheConversation` ✅ | 改动波及截断文案时红 |

复核：2026-12-04 `./mvnw -o -pl claw4j-governance -am -Dtest=JdbcApprovalsTest test` —— 16 用例全过；
先红时正是 "叫醒的目的是接着把这轮做完" 这条失败（末句含"如实回答用户"）。

## 缺口

- 光改文案**不保证**它真接着做：模型仍可能自己判断"任务到此为止"。行为层要看实跑
  （`.scratch/demo-reconcile/issues/04-eight-step-dryrun.md`），不在本票钉。
- 不做"批准后续跑沿用原 tool-call 栈"（OpenClaw 的行内等待那一支）：ADR-0053 已裁决不做，
  本票不动那个取舍。

## 追加（2026-12-05）：待批那句从「没有执行」改成「已提交审批」

**用户裁决**：这条要改；理由是"没有执行"是完成态，和叫醒文案"已经跑完了"说的不是一回事。

**证据**：`recon22` 探针里同一条 `bash -c 'echo probe-ok'` 换来两个 `allow-once`
（`dc24dd73` / `74163534`，`args_digest` 同为 `07ffb815…`，间隔 11 秒），审计里两条
`rerun:` 都 `succeeded`——命令跑了两遍。对话历史里顺序是：assistant「这个动作没有执行…批准之后才会执行」
→ user「[已执行] …不要再跑一次」。模型按前一句又发了一次。

**改法**：`ApprovalPendingStop#text` 改为
「已提交审批（编号 `<id>`）。批准之后框架会执行，并把结果发回这段对话；不要再发这条命令。」
`ApprovalNotes#executedNote` 不动（它本来就是"已经跑完"）。

**用例**：`ExecToolTest#undecidedStopsTheTurnAndNamesTheApproval`、
`ToolGovernanceTest#withoutApprovalStopsTheTurn`、`ApprovalFlowTest`（待批那条断言）——
都改成断言「已提交审批 / 不要再发这条命令」且**不含**「没有执行」。

**没做**：回灌从 USER 消息改成 SYSTEM（用户提的第 2 条）。查了 `SessionMemoryAdvisor`：
它把 SYSTEM 事件当"存下来的系统提示"（`latestStoredSystemPrompt`，查的时候还
`excludeSynthetic`），而我们的叫醒正是 synthetic；直接把这条改成 SYSTEM，要么被当系统提示、
要么被排除，不是"换个枚举"。要做得改入站→落库→提示三段，属于结构性改动，另议。

**2026-12-05 补：上游并没有「系统事件」这一层。** 查 `src/agents/bash-tools.exec-approval-followup.ts`：
批准后的续跑就是一个**普通 agent 轮次**——`callGatewayTool("agent", {sessionKey, message, idempotencyKey: "exec-approval-followup:<approvalId>", inputProvenance: {kind: "inter_session", sourceTool: "exec_approval_followup"}})`，
message 由 `buildExecApprovalContinuationFallbackPrompt` / `buildExecDeniedFollowupPrompt` 拼，
里面写的是 **"Do not run the command again."** + 原文结果；session 起不来才回退成直发消息（`sendMessage`）。
文档里的「系统消息」指的是会话事件流里的 `Exec finished` / `Exec running`，不是 role=system 的消息。
所以「改成真正的系统事件」不成立；我们现在的 synthetic 轮次与它同构。

**另：本票开头「OpenClaw 的 follow-up 是继续」与源码不符。** 当前 main 的 prompt 末句是
"Reply to the user in a helpful way. If it succeeded, share the relevant output."——是**汇报**口径。
我们留「接着把这轮还没做完的做完」是**故意偏离**（为了让一次对话走完多个步骤），不是照抄上游。

**2026-12-05 再补：官方原语要 2.1，本仓是 2.0.2。** 试过把 `ApprovalPendingStop` 改成继承
`ToolCallConfirmationRequiredException`，编译直接失败（`cannot find symbol`）——那个类和
`ToolCallDecisions` / `executeToolCalls(prompt, reply, decisions)` 都是 Spring AI **2.1** 才有的，
BOM 里钉的是 `spring-ai.version=2.0.2`，本地 .m2 里的 2.1.0-SNAPSHOT 是别的项目留下的。
所以"换成官方暂停信号"与"照抄取待确认/恢复"都要先升 2.1，是独立的一件事；
不升级的话只能借**形状**（审批编号当 awaiting key），API 借不了。

**2026-12-05 再补：借来的父类还掉了（升 2.1 之后）。**
`ApprovalPendingStop` 改为继承 `ToolCallConfirmationRequiredException`；编号编进 tool call id
（`approval:<id>`），由 `ChatClientAgentPort` 在非流式与流式两处取出并换成原本文案。
用例：`StreamingCappedAnswerTest#pausedStreamCarriesTheApprovalSentence`（流式暂停帧正文为空时
也必须把编号露出来）、`ExecToolTest#undecidedStopsTheTurnAndNamesTheApproval`（改断言 `getMessage()`）。
`ExecContextToolCallback` 的"原样放出去"判定补上这一族——不补的话信号会被 `MethodToolCallback`
包成工具结果，模型又拿到第二次发言机会。
