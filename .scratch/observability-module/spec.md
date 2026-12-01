Status: ready-for-agent

# 观测独立成模块：`claw4j-observability`

## Problem Statement

`io.github.claw4j.agent.observability` 是 `claw4j-agent` 里最大的一块：18 个文件、3479 行，
比刚切走的 toolaccess（2893 行）还大。它回答的是「这一轮跑下来的东西以什么形状被记录下来」，
与「对话怎么走」没有关系，却和 `audit`（2129 行）、`approval`（2115 行）挤在同一个 jar 里。

三个具体麻烦：

1. **换一个观测后端要动整个 agent 的发布。** OTel provider 的建法、出口的开关、导出的健康度
   都在这块里，而它们与 agent 的其余 11000 行同生共死。
2. **一次改动要在 23262 行里找落点。** 「给 span 加一个属性」与「改工具的计量口径」看着是两件事，
   落到仓库里是同一个包。
3. **它不认识编排，编排却认识它。** 外部只有 3 个 main 文件（`AgentAutoConfiguration`、
   `approval/ApprovalRequiredToolCallback`、`turn/ChatClientAgentPort`）与 7 个测试引用它，
   方向是单向的——这正是一条可以立起来的边界。

## Solution

一张票：把 17 个类搬成新模块 `claw4j-observability`，包名去掉 `agent` 这一层；
`MeteredToolCallback` 留在 agent（它同时写审计与指标，跨在两边）；
4 个测试文件跟着搬。裁决与代价见 ADR-0056。

| 票 | 事 | 依赖 | 状态 |
| --- | --- | --- | --- |
| 01 | 抽出 `claw4j-observability`，`MeteredToolCallback` 留在 agent | — | resolved |

## 不做什么

- 不改任何一行业务逻辑。判据是原有 1116 条用例一条不差。
- 不拆 `MeteredToolCallback`。把「写审计事件」与「记指标」分成两层委托，要把
  `awaitingApproval` → `toolStarted` → `toolFinished` 这条时序整链重验一遍，属另一件事（ADR-0056 方案 B）。
- 不重排包内结构。`quality` 子包原样保留。
- 不碰 `agent.audit`、`agent.approval`。
