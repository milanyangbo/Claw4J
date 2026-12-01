Status: resolved

# 用量与并发的边界：账号级 token 额度 + 全局并发上限

## Problem Statement

这个仓有三样叫"预算"的东西，没有一样是"这个账号今天能烧多少 token"：

- `PromptBudget`：拼提示词时的字符上限；`RetryBudget`：一次失败最多重试几次；
  `ToolCallBudget`：一轮最多调几次工具。

历史上有过两次尝试，都被拆掉了：A04 的 run 级预算（run 只活一轮，"跨轮累计"从来没成立，
ADR-0025）、A25/A26 的会话级预算（随 ADR-0027 决定五删除，结论是"额度挂目标"——而目标从未落地）。
于是今天**一个 token 上限都没有**，`ChatClientAgentPort#cappedText` 里那句"额度是目标的 token budget"
描述的是一个不存在的防线。

并发也一样：`ConversationLane` 管的是同一段对话串行（粒度是一个人），`claw4jStreamExecutor`
管的是线程池（core 4 / max 32 / 队列 200），且只覆盖 HTTP 这一条路。飞书、Slack、定时任务
各走各的线程，**没有一处回答"整机同时在跑多少轮"**。

后果是账单不是崩溃：`RetryBudget` 允许 16 次尝试，乘上并发，几分钟就能把供应商配额打满——
而 429 往往正是自己刷出来的。

## Solution

账本落库、轮边界拦、并发用信号量。裁决与代价见 ADR-0059。

| 票 | 事 | 依赖 | 状态 |
| --- | --- | --- | --- |
| 01 | 账号级每日 token 额度：`agent_usage_window` + 轮边界先问后扣 | — | resolved |
| 02 | 全局并发上限：三条入口共用一个信号量，满了回"忙" | — | resolved |

## 不做什么

- 不做目标（goal）级额度。ADR-0027 决定五的原始意图，前提是先有 goal 实体（现在没有）。
- 不做追加额度接口（撞线后加给谁、要不要审批，是另一张票，会用到审批链）。
- 不做按模型/按角色的分别配额（`claw4j.model.tokens` 已按 `route` 与 `role` 分维度）。
- 不改 `RetryBudget` / `CooldownStore` / `RouteGate`：它们管"重试几次、这家还能不能用"，
  与"今天一共能用多少"正交。
- 不做集群级并发上限：信号量是进程内的，多实例时实际是"每实例 N"，这条写在 ADR 的代价里。
