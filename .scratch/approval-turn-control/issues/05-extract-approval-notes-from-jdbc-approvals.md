# 票 05：把「说给人听的话」从 JdbcApprovals 抽出去

**Status:** resolved

**裁决来源：** 无需 ADR：纯搬代码，不改行为、不改契约、不碰表。
（结构依据：`docs/agents/codebase-design` 的"一处改，一处读"——调度与文案是两件会各自变的事。）

## 一句话

`JdbcApprovals` 787 行里混着两类东西：**落库与调度**（SQL、`claim`、`executeThenWake`、`wake`）
和**文案生成**（六个静态方法，纯函数、无状态）。后者搬进同包 `ApprovalNotes`，一行不改。

## 事实

- 787 行，其中文案约 130 行，全部是 `private static`、只依赖 `ApprovalChoice` / `ApprovalVerdict`
  两个公开枚举——**没有一处碰到 `jdbc` / `executor` / `Row`**，所以搬走不需要给任何东西开口子。
- 搬走之后 `JdbcApprovals` 里不再有中文字面量（除日志），读它时看到的是流程，不是措辞。
- 票 02 的缺口里写了"本票删约 90 行但不拆类"——那张票不拆是对的（混进来 diff 就读不出行为变化），
  拆是这一张的事。

## 方案

新建 `claw4j-agent/.../approval/ApprovalNotes.java`（`final`，私有构造，纯静态），搬六个：

| 方法 | 用在哪 |
| --- | --- |
| `approvedText(ApprovalChoice, int)` | 点完批准回给操作者那句 |
| `executedNote(String, ApprovalChoice, int, String)` | 执行成功后叫醒原对话 |
| `failedNote(String, RuntimeException)` | 执行失败后叫醒原对话 |
| `deniedNote(String, String)` | 拒绝后叫醒原对话 |
| `deniedText(String, String)` | 拒绝后回给操作者那句 |
| `refusalText(ApprovalVerdict)` | 名单外/自己批自己 |

**`denialTrailer(Reached)` 不搬**：它的入参 `Reached` 是这一侧的控制流枚举（`DELIVERED` / `NO_AGENT` /
`NO_ORIGIN` / `FAILED` / `SILENT`），跟着 `wake()` 走。为了搬它把 `Reached` 也拽出来，
是为了整齐而制造耦合——不划算，**留着**。

方法体逐字复制，javadoc 一起搬（那些 javadoc 里的"为什么"是这一处的全部价值）。

## TDD 用例清单

本票没有新行为，所以表里钉的是**搬家之后原有断言还钉不钉得住**——每条都是一次反例验证。

| 判什么行为 | 用例名 | 先红的样子 |
| --- | --- | --- |
| 批准回复的「正在执行」仍然被钉着 | `ApprovalFlowTest#approvingStartsTheNextTurnInTheSameConversation`、`ApprovalFlowTest#legacyApprovalRecordStillParses` ✅ | 把 `ApprovalNotes#approvedText` 里的「正在执行」改成「正在处理」，这两条都红 |
| 执行后的叫醒文案 `[已执行]` 仍然被钉着 | `ApprovalFlowTest#approvingStartsTheNextTurnInTheSameConversation` ✅ | 把 `executedNote` 的 `[已执行]` 改成 `[已完成]`，这条红 |
| 拒绝的 followup 仍然被钉着 | `ApprovalFlowTest#denyingTellsTheSameConversationTheCallDidNotRun` ✅ | 把 `deniedNote` 的「不要再重试同一个调用」改成「不要重试同一个调用」，这条红 |
| 自己批自己那一档的拒绝话仍然被钉着 | `ApprovalFlowTest#theRequesterCannotApproveTheirOwnRequest` ✅ | 把 `refusalText` 的「不能自己批」改成「不可以自己批」，这条红 |

**订正（2026-12-01 实测）**：表里原先写「`[已执行]` 由 `approvalRunsTheFrozenPlanWithoutTheModelResending` 钉着」是错的
——那条只断言审计行，不碰文案；`[已执行]` 实际被 `approvingStartsTheNextTurnInTheSameConversation` 断言（第 201 行）。
`legacyApprovalRecordStillParses` 也断言「正在执行」，一并列上。

复核：2026-12-01 `./mvnw -o clean verify` 全绿——1089 用例，失败 0 / 错误 0 / 跳过 0（原 1082 + 本票新增）。

## 附带对账

`ApprovalPendingStop#text`（`claw4j-core`）的 javadoc 还写着"批准之后框架会要求模型原样重新发起，
所以文案要加『现在』两个字"——那是票 02 之前的事实。已按现状改写：`现在` 这半句仍然准确
（说的是待批这一刻），但理由不再是"为了不与后续通知打架"，而是"这个语义本身没变"。
只改 javadoc，**不改文案**：文案改一个字要连带改断言，收益只是少两个字。

## 缺口

- **只搬这六个**。`JdbcApprovals` 搬完是 681 行（SQL、`claim`、`executeThenWake`、`wake`、行映射），
  不再往下切——再切就要动状态传递，那是行为变化，不是这次的事。
- `Reached` 与 `denialTrailer` 留在原处（见上）。
- 不搬 `ApprovalPendingStop#text`：它在 `claw4j-core`，`claw4j-agent` 依赖不了反方向。

## 验收

- 那六个方法的字面量都搬走了：`JdbcApprovals` 里剩下的中文字面量只剩两类——
  `Result` 的 `detail`（要拼 `row.status()`、跟 `decide()` 的控制流绑在一起）与
  `denialTrailer`（绑 `Reached`）、以及日志格式化串。**本票明确不搬前两类**，
  所以判据不是"一个字面量都不剩"（那句写在初稿里，做不到）。
- 行数账：787 → 681 行。
- 上表四条按"先红的样子"各红一次（实测 4 条同时红，见订正），再回退到绿。
- `./mvnw -o clean verify` 全绿；`scripts/check-ticket-cases.sh` 通过。
