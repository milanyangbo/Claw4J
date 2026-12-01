# 票 02：批准之后由框架执行，带真实结果再叫醒模型

**Status:** open

**裁决来源：** ADR-0053 第 2 条。依赖票 01（固定文案），是票 03（行内等待）的执行底座。

## 事实

| 项 | 现状 | 出处 |
| --- | --- | --- |
| 批准后谁执行 | 叫醒模型，**模型重发同参数**才兑现 | `AgentExecApprovalPort.decide()` → `approvals.redeem(owner, toolName, digest)`，`:115` |
| 凭据 | `owner + tool_name + args_digest` 全中才兑，且一次性（`consumed_at`） | `JdbcApprovals.REDEEM_SQL` `:102` |
| 因此文案必须啰嗦 | `grantedNote()` 要附「已批准的那次调用，原样重新发起（一个字符都别改）」 | `JdbcApprovals.java:554` |
| 已知坑 | 代码注释记着实测「重复发起三次、批了三次，一次都没跑成」 | 同上 `:561` 附近 |
| 本次验收 | `fd34da9f` 批前无人处理、模型没重发，命令始终没跑 | `.scratch/approval-visible` 结果表 |
| 冻结件 | `frozen_plan` 在登记时就落库（exec 存 `{cwd, command}`，其它工具存参数原文） | `JdbcApprovals.ASK_SQL` `:116` |
| OpenClaw 的做法 | 批准后由**网关自己执行**，完成后用固定文案 + `idempotencyKey: exec-approval-followup:<id>` 叫醒 | `src/agents/bash-tools.exec-approval-followup.ts` |

差别在于：我们把「执行」这件事交给了模型，于是既要它记住参数、又要它原样重发，失败面自然大。
冻结件已经在库里了，执行端根本不需要模型再给一次参数。

## 步骤

1. 抽 `ApprovedExecutor`：入参是审批行（`tool_name` + `frozen_plan` + `owner` + `principal_snapshot`），
   出参是执行结果 + 审计。exec 与 MCP 写工具共用同一个入口——`frozen_plan` 对非 exec 存的就是参数，语义已成立。
2. `decide(ALLOW_*)` 改为四步：落结论 → **框架执行** → 写审计（带 `approval_id`）→ 用真实结果叫醒原会话。
3. 叫醒文案照 OpenClaw 七行那支改写（中文）：已完成、别重跑、精确结果、如实回答成功/失败。
4. 幂等：`idempotencyKey = exec-followup:<approvalId>`；`consumed_at` 从「执行时占用」提前到「执行前占用」，
   两个并发调用只会有一个拿到。
5. 执行失败：新终态 `terminal_reason='exec-failed'`，结论仍是 `allowed`（批是对的），但补一句「执行失败、原因在日志」。
   是否允许重批：**不自动重批**——用户再发一次会生成新的一条，旧的失败行留作证据。
6. `grantedNote()` 简化。`exactCall()` 那段留给 `allow-always` 的持久放行路径（那条仍要靠模型发起下一次）。

## 判据

| 判什么 | 怎么判 | 先红的样子 |
| --- | --- | --- |
| 模型不重发也执行 | 批准后不做任何模型调用，`refunds.jsonl` 多一行 | 文件不动（今天的行为） |
| 不重复执行 | 同一 id 再 resolve 一次 → 返回 false，文件仍只多一行 | 跑两遍、退两次款 |
| 审计对得上 | `tool.action.finished` 带 `approval_id` 且 `status=succeeded` | 审计缺编号，或先写审计后执行 |
| 失败有终态 | 执行抛错 → `terminal_reason=exec-failed`，出站说清 | 停在 allowed、什么都没发生 |
| 冻结件仍是凭据 | 冻结件被改动过的行不能执行 | 按库里现改的参数跑 |

## TDD 用例清单

| 判什么行为 | 落在哪 | 先红的样子 |
| --- | --- | --- |
| 批准即执行（无模型参与） | `claw4j-app` `ApprovalFlowTest` | 文件不动 |
| 同一批准只能兑现一次 | `ApprovalFlowTest` + `ExecApprovalTest`（已有 redeem 一次性用例可扩） | 二次执行 |
| 冻结件不一致仍拒 | `claw4j-app` `ExecApprovalTest`（已有 `:144` 那条） | 按新参数执行 |
| 执行失败落 `exec-failed` | `ApprovalFlowTest` | 无终态 |

## 验收

- `./mvnw -o clean verify` 全绿（带 `.env`）。
- `local` 端到端：批准那一刻命令**自己跑了**，模型没被要求重发；`refunds.jsonl` 与审计时间戳相差不到 1 秒。
- 与票 01 同时生效时：pending → 固定文案 → 批 → 执行 → 带结果叫醒，全链路只有一条出站来自模型。
