Status: resolved

# 审计与审批独立成模块：`claw4j-governance`

## Problem Statement

`claw4j-agent` 里还留着两块与编排无关的东西：

- `io.github.claw4j.agent.audit`（15 个类、2129 行）：这一轮发生过什么，以什么形状留成流水。
- `io.github.claw4j.agent.approval`（14 个类、2115 行）：这次调用要不要先问人，人点了之后怎么落。

它们的变化原因不是「对话怎么跑」，而是「记什么事实」「谁批的」。三块（加上已切走的 observability
3479 行）规模相近、变化原因互不相干，正是 ADR-0010 判据三说的形状。

三处反向依赖挡在中间：`PiiRedactor` 在 `agent.advisor`、审批闸读作用域要 `MeteredToolCallback`、
判「是不是定时任务」要 `SessionKeys`。

真正的难点不在依赖，在**覆盖率**：这两块现在只有 15.1% 的行覆盖，而撑起它们的大部分用例是
留在 agent 的整机集成测试（`ApprovalFlowTest`、`ExecApprovalTest`、`PersistenceSchemaTest`），
搬不动。分模块的 JaCoCo 闸按模块算，所以这一票必须给它们写自己的用例。

## Solution

一张票：28 个类搬成新模块 `claw4j-governance`（`audit` / `approval` 两个子包），只依赖 core；
三处反向依赖就地解掉；迁移不搬（V5 已执行过，checksum 钉在库里）；补真库用例把覆盖率抬到 69.2%。
裁决与代价见 ADR-0057。

| 票 | 事 | 依赖 | 状态 |
| --- | --- | --- | --- |
| 01 | 抽出 `claw4j-governance`，解三处反向依赖，补真库用例过覆盖率闸 | — | resolved |

## 不做什么

- 不拆成两个模块。`approval → audit` 是一条真实的链（被拦下要写 `blocked`，批准之后要在审计里带
  `approval_id`），拆开就变成跨模块的隐式契约（ADR-0057 方案 1）。
- 不搬迁移。`V5__run.sql` 里六张表早已执行过，拆一份等于让已部署的库下次启动报验证失败。
- 不把 agent 的整机集成测试搬进来。那会把「一次对话跑得通」和「闸自己的规则」混成一份，
  正是 ADR-0056 退场条件警告过的形状。这里只要**只依赖一张表**的用例。
- 不追求全覆盖。`ApprovalRequiredToolCallback` / `AgentExecApprovalPort` / `ElevatedCommand` /
  `CatalogPlanRunner` / `Elevations` 仍在 0 覆盖，写进票的缺口，下一张票再说。
