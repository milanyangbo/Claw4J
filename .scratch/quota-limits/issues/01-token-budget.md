# 01: 账号级每日 token 额度

**What to build:** 每个用户每个额度窗口能用多少 token 有上限，撞线的那一轮不调模型、回一句话。
账落在 `claw4j_run.agent_usage_window`（governance 的 `V9`），一人一行，换窗口就地重置。

**裁决：** [ADR-0059](../../../docs/adr/0059-quota-and-concurrency-limits.md)

**Blocked by:** —

**Status:** resolved

## 做什么

- core 新增端口 `io.github.claw4j.domain.port.TokenBudget`（`enabled` / `allows` / `charge`），
  agent 只认这个接口，不认识实现。
- governance 新增 `quota` 包：`QuotaProperties`（`claw4j.quota`）、`JdbcTokenBudget`；
  新迁移 `V9__usage_quota.sql` 建 `claw4j_run.agent_usage_window`。
- agent 新增 `turn/TokenQuota`：轮入口问、轮收尾扣；拿不到 usage 不扣但计数。
- 接线在 `AgentPersistenceConfiguration`（实现）与 `AgentAutoConfiguration`（注入到轮入口）。
- 治理模块的真库测试要跑两条迁移链（agent 的 V3–V6 + 自己的 V9），`PostgresDb` 改成多 location。

## 表设计（对齐 OpenClaw）

两列是**起点 + 累计**，没有 `day` 这种"算好的逻辑日"：

```sql
create table claw4j_run.agent_usage_window (
    principal         text        primary key,
    window_started_at timestamptz not null,   -- 事实：这个窗口从哪一刻开始
    tokens_used       bigint      not null default 0,
    updated_at        timestamptz not null default now()
);
```

依据：OpenClaw 的会话条目存 `sessionStartedAt` + `totalTokens`，过期与否由
`resolveDailyResetAtMs(now, atHour)` 读时现算（`gateway-protocol/src/schema/sessions-goal.ts`、
`src/config/sessions/reset-policy.ts:94-104`）；它的额度挂在 goal 上（`tokenBudget` / `tokensUsed` /
`budget_limited`）。本仓的 goal 层 2026-11-25 下线，所以取它的**形状**（事实 + 累计 + 读时算边界），
挂载点换成账号。ADR-0026 吃过"存逻辑日"的亏，这次不再犯。

换窗口写进同一条 upsert：`case when 行上的起点 >= 这一笔的起点` 就累加，否则整行重置。
读的时候同理——旧窗口的行按 0 算，所以不需要任何定时任务。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 没记过账的人放行（表里没行不等于用完了） | `JdbcTokenBudgetTest#freshUserIsAllowed` | 把"查不到"当成 0 与上限比较，写成 `>=` 时新用户直接被拒 | ✅ |
| 两次记账是相加，不是覆盖 | `JdbcTokenBudgetTest#chargeAddsUpInsteadOfOverwriting` | 先查再写回：并发两笔下后一笔覆盖前一笔，额度凭空变多 | ✅ |
| 花到上限之后才拒（等于上限还能用） | `JdbcTokenBudgetTest#blocksOnceTheLimitIsSpent` | `>=` / `>` 写反：花到 99 就拒，或者花超了还放行 | ✅ |
| 跨过换窗口的时刻从零开始 | `JdbcTokenBudgetTest#windowRolloverStartsFromZero` | 存逻辑日：改了 at-hour 或时区之后旧行不重算，过期的窗口判成新鲜 | ✅ |
| 换窗口之后记账是整行重置 | `JdbcTokenBudgetTest#chargeAfterRolloverResetsInsteadOfAccumulating` | 无条件累加：旧窗口的量被带进新窗口，额度一到点就又满了 | ✅ |
| 上限配 0 时一次库都不碰 | `JdbcTokenBudgetTest#disabledLimitWritesNothing` | 少了短路：没开额度也照写，等于给每个部署加了一张表的写放大 | ✅ |
| 库读不出来时放行，不把活停了 | `JdbcTokenBudgetTest#readFailureLetsTheTurnThrough` | 异常冒到轮入口：库抖一下，所有人都收到"内部错误" | ✅ |
| 撞线回一句话，并计入拒绝 | `TokenQuotaTest#overQuotaAnswersWithoutCallingTheModel` | 少了这次判断：额度用完了还在调，而且没人知道 | ✅ |
| 有额度时不说话 | `TokenQuotaTest#underQuotaStaysQuiet` | 反过来把正常那一路也拒了 | ✅ |
| 额度没开时连问都不问 | `TokenQuotaTest#disabledBudgetIsNeverAsked` | 每轮都查一次库，还多记一堆"拿不到 usage" | ✅ |
| 记账扣的是响应里报的总量 | `TokenQuotaTest#chargeRecordsWhatTheResponseReported` | 只扣 `promptTokens`：工具循环那几轮的输出全漏掉 | ✅ |
| 拿不到 usage 时不扣，但单独计数 | `TokenQuotaTest#missingUsageIsCountedAsUnmeasured` | 记 0 当成"花了 0"：流式没有 usage 时额度永远不涨 | ✅ |
| 响应压根没有元数据时按"没有数"处理 | `TokenQuotaTest#emptyResponseIsTreatedAsUnmeasured` | 空响应被当成 0 花费，或者直接 NPE | ✅ |
| 写库失败不影响这一轮 | `TokenQuotaTest#chargeFailureDoesNotFailTheTurn` | 异常冒出去：账写不进去，用户的回答也跟着没了 | ✅ |

## 没做的（有票才做）

- **追加额度接口**：撞线后怎么加、加给谁、要不要审批，是另一张票（会用到审批链）。
  对应 OpenClaw 的 `/goal resume`——它只对 `budget_limited` 开新窗口，我们没有那个状态机。
- **按目标（goal）的额度**：ADR-0027 决定五的原始意图，前提是先有 goal 实体，现在没有。
- **历史行与归因**：这张表就地重置、不留历史。要"某天花了多少"另开一张账，或读
  `claw4j.model.tokens`。

## 缺口与已知边界

- **流式的 usage 依赖供应商**：多数厂商要显式开 `include_usage` 才在末帧带 usage，
  没带的那一轮不扣、只记 `unmeasured`。账会偏少，偏少的方向是安全的（额度到得晚），
  但"这个账号今天到底花了多少"不能拿这张表当账单。
- **账是"一轮的总量"**：要按调用归因得看 `claw4j.model.tokens`。
- **默认关**（`claw4j.quota.tokens-per-user-per-day: 0`）：这个数取决于合同与预算，
  拍一个默认值会让第一天上线的用户撞线。
- **读不到库时放行**：代价是库挂了的那段时间额度不生效。这是刻意的取舍（不把基础设施故障
  说成业务限制），代价写在 ADR 里。

## 复核

复核：2026-12-01 `./mvnw -o clean verify` —— 13 个模块 BUILD SUCCESS，失败 0 / 错误 0 / 跳过 0，
全仓 1206 条用例全过（真模型那条 `ChatPipelineTest#realModelTurnsNaturalLanguageIntoTheRightToolCall`
当次被它自己的 402 余额不足挡下，与本次改动无关，已用 `-Dtest='!…'` 排除）；
`claw4j-governance` 11 个测试文件、单文件最多 13 个方法、行覆盖率 69.5%；
`claw4j-agent` 20 个文件、覆盖率 69.2%。
