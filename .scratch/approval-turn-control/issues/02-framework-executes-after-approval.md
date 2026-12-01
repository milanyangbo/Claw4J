# 票 02：批准即执行

**Status:** resolved

**裁决来源：** ADR-0053 裁决 2。依赖票 01（已落地），是票 03 的执行底座。

## 一句话

批准之后由**框架**按审批单里存的命令跑一次，不再等模型重发；
"等模型重发"那一整套（`redeem` + 冻结件比对 + 教它原样重发的文案）随之删掉。

## 现在为什么不行

| 项 | 现状 |
| --- | --- |
| 批准后谁执行 | 叫醒模型，它**重发同参数**才兑现（`AgentExecApprovalPort:115` → `redeem`）|
| 实测 | 两次端到端：批准后 **0 条工具调用**，`consumed_at` 为空 |
| `redeem` 的作用 | 重发时认出「这条批过」，并把批准标成用掉 |
| 与「批准即消费」 | **互斥**：decide 一写 `consumed_at`，执行时 `redeem` 查 `consumed_at is null` 必然落空，接着又 `ask()` 出一条没人看的 pending |

所以两条路只能留一条。留「框架执行」。

## 改法

```
模型调工具 → 闸：
  ① 上下文里有批准编号 → 放行        ← 框架执行的那一趟
  ② 持久放行表命中     → 放行        ← allow-always，今天就有
  ③ 否则               → 登记 pending → 抛停止（票 01 已落）

人批准 → decide：
  ④ 一条 SQL：pending → allowed，同时写 consumed_at / consumed_by
  ⑤ 异步跑 frozen_plan → 带真实结果 wake
```

## 步骤

1. **让闸认编号**：新增 `ContextKeys.APPROVAL_ID`（`ToolContext` 的键）与 `ExecCallContext.approvedBy`；
   `AgentExecApprovalPort.decide()` 与 `ApprovalRequiredToolCallback.call()` 各加一个前置分支——
   有编号就放行并写 `audit.granted(...)`，没有才走 `ask()`。
   审批询问点在工具内部（`SandboxedExecBackend`），绕不过去；既然绕不过去，就让它认编号而不查库。
2. **`decide()` 批准即消费**：`CLAIM_SQL` 增一版，把 `consumed_at = now(), consumed_by = ?` 一起写掉。
   删 `grantedNote()` / `exactCall()`；`executedNote()` / `failedNote()` 已写好，沿用。
3. **删 `redeem` 一族**：`Approvals.redeem()` / `Grant` / `REDEEM_SQL` / `grantOf()` / 冻结件比对。
   四个测试文件跟着改，其中三条用例测的是**正在消失的能力**，删掉而不是改绿：
   `ExecApprovalTest#approvedCommandRedeemsTheGrant`、`PersistenceSchemaTest` 按 `Grant::id` 的两条、
   `ApprovalFlowTest#aChangedArgumentDoesNotRideOnAnEarlierGrant`。
4. **执行器**：`ApprovedPlanRunner` 从可选变必需（`JdbcApprovals` 回一条构造）。实现放装配层，
   只做三件事：取回调、拼 `ToolContext`、call。
   - 必须取**套过闸**的那份（`ToolCatalog`）：裸回调没有闸，走它们会重新 `ask()`。
   - 不能用 `catalog.byName()`：它按 `anonymous()` 解析，`sandboxed=false`（`ToolPolicyContext:40`），
     开沙箱的部署里 `Bash` 会被筛掉。用 `toolsFor(ToolPolicyContext.of(channel, owner).withSandboxed(...))`
     ——与主链 `PromptComposer:244` 一致。
   - **不自己写审计**：闸里的 `audit.granted(...)` 已写 `approval_id`，`MeteredToolCallback` 管指标与 `failed`。
5. **同批发布**：票 01 与票 02 必须一起上。只上 01 是「不乱说话了，但批了也不执行」——实测到的回归。

## 表：不动

用到的列全是现成的。`ck_approval_request_state` 里 `allowed` 那一支**没有**要求 `consumed_at is null`
（只有 denied / expired / cancelled 三支写了），所以「allowed 且已消费」本来就合法，批准时写 `consumed_at`
不需要改约束。

`args_digest` 建表注释自己写着「这一列是 OpenClaw 没有的」，它靠「同参数跨执行复用一次批准」才存在。
`redeem` 退役后它从**判定依据**退化成**记录**，表反而更接近 OpenClaw。

代码里新增的只有 `ContextKeys.APPROVAL_ID` 与 `ExecCallContext.approvedBy`，**都不落库**。

## 判据

| 判什么 | 怎么判 | 先红的样子 |
| --- | --- | --- |
| 批准即执行、模型零参与 | 批准后不再调模型，`refunds.jsonl` 多一行 | 文件不动（今天） |
| 不多登记一条 | 框架那次调用之后，`approval_request` 仍是原来那一条 | 多出一条 pending |
| 不重复执行 | 同一 id 再 decide 一次 → 拒绝，文件仍只多一行 | 跑两遍、退两次款 |
| 沙箱部署也取得到工具 | `sandboxed=true` 时仍能取到 `Bash` | 取不到（用 `byName()` 就会这样） |

## TDD 用例清单

| 判什么行为 | 用例 | 先红的样子 | 结果 |
| --- | --- | --- | --- |
| 批准那一刻执行冻结计划，不靠模型重发 | `ApprovalFlowTest#approvalRunsTheFrozenPlanWithoutTheModelResending` | `expected: 1 but was: 0` | ✅ |
| 批准即消费：批准那一刻就标成用掉，同一条命令再发一次不再放行 | `ExecApprovalTest#approvalConsumesTheGrantEagerly` | 「再发一次仍 ALLOW_ONCE」 | ✅ |
| 框架执行那一趟：上下文里有编号就直接执行，不再问一次 | `ToolGovernanceTest#anApprovedRunExecutesWithoutAskingAgain` | 又 `ask()` 出一条新 pending | ✅ |
| 待批即截断、文案带编号 | `ToolGovernanceTest#withoutApprovalStopsTheTurn` | 返回工具结果而非抛信号 | ✅ |
| 生产反射包装里信号不被吞 | `ExecToolTest#pendingSurvivesTheProductionWrapper` | 抛 `ToolExecutionException`，文中出现 `Tool call limit` | ✅ |
| 换参数就是另一次 | `ExecApprovalTest#aChangedCommandDoesNotRideOnTheOldApproval` | 按旧批准执行了新命令 | ✅ |
| 沙箱部署也取得到工具 | （无） | 取不到、按失败处理 | ⏳ 见缺口 |

复核：2026-12-01 `./mvnw -o clean verify` 全绿（1082 条用例，失败 0 / 错误 0 / 跳过 0）；
`local` 端到端实跑：待批 → 文案带编号 `5b47b689` → 批（`consumed_by=ethan`，批准那一刻就写）
→ 审计 `rerun:5b47b689… / succeeded / approval_id=5b47b689` → 唤醒带真实 `uname -a` 输出
→ 再批一次 `already_decided`；全程审批表只多了一条，没有重复 pending。

## 验收

- `./mvnw -o clean verify` 全绿（带 `.env`），`scripts/check-ticket-cases.sh` 通过。
- `local` 端到端：要跑命令的请求 → 收到「编号 X」→ 批 → **命令自己跑了** → 带真实结果回推；再批一次 → 拒绝。

## 缺口

- **沙箱部署里取工具那条没有用例钉**：`CatalogPlanRunner` 走的是
  `ToolPolicyContext.of(channel, owner).withSandboxed(...)`（而不是 `byName()` 的 `anonymous()`），
  但没有用例把 `sandboxed=true` 那一支跑一遍；现在靠代码读得对维持。
- 执行失败后要重批（按「尝试」计数，不复用旧行、不自动重跑）。
- `Approvals` 端口删 `redeem` 属公开契约变更，已在 ADR 记录。
- `JdbcApprovals` 912 行：本票删约 90 行，但**不拆类**——拆是另一件事，混进来 diff 就读不出行为变化。
