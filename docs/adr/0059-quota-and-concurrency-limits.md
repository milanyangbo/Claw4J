# ADR-0059：用量与并发要有上限，撞线要说出来

**日期**：2026-12-01
**状态**：accepted（票 01、02 已落地）

## 背景

今天这个仓**一个 token 上限都没有**。听起来不像，因为有三样东西都叫"预算"：

| 名字 | 它其实管什么 | 位置 |
| --- | --- | --- |
| `PromptBudget` | 拼提示词时的**字符**上限（上下文别撑爆） | `agent.persona` |
| `RetryBudget` | 一次失败最多重试几次、退避多久 | `model.failover` |
| `ToolCallBudget` | 一轮最多调**几次**工具 | `toolaccess` |

三个都不是"这个账号今天能烧多少 token"。而按 token 计费的是模型调用，一轮里工具循环跑 10 圈就是
10 次调用——成本恰恰在次数管不住的那一段。

历史上有过两次尝试，都拆掉了：

- `agent_run.budget_used` / `budget_tokens`（A04）：run 的寿命只有一轮，所谓"跨轮累计"从来没成立过
  （ADR-0025 记录了这次翻车）。
- `agent_session_budget`（A25/A26）：随 ADR-0027 决定五一起删掉——结论是"额度该挂目标（goal）"，
  但**目标本身没落地**（库里没有 goal 表，`update_plan` 那张进度卡是另一件事）。于是额度这一项
  从"要重建"变成了"没人再提"。

同一个 ADR 决定五还留了一句断言在代码里：`ChatClientAgentPort#cappedText` 的注释写着"额度是目标的
token budget，而这一轮绕了太多次是两件事"。这句今天仍然正确——**但没有目标额度，所以上限是零**。

第二件缺失是并发。现在有两道闸，都不管"同时在跑多少轮"：

- `ConversationLane`：同一段对话串行，粒度是**一个人**，不是全局；
- `claw4jStreamExecutor`：线程池 core 4 / max 32 / 队列 200，满了回 503。它管的是**线程**，
  而且只在 HTTP 这一条路上——飞书、Slack、定时任务各走各的线程，池管不到。

后果不是崩溃，是**账单**：一次重试风暴（`RetryBudget` 允许 16 次尝试）乘上并发，可以在几分钟里
把一个月的配额刷爆；而 429 本身常常就是自己刷出来的（供应商侧配额被自己打满）。

## 可选方案

1. **引 Resilience4j**（RateLimiter + Bulkhead）。通用、现成，但与 `CooldownStore` / `RouteGate` /
   `RetryBudget` 那套按供应商信息分类的状态会打架（ADR-0058 已拒过一次），而且它管的是"调得多快"，
   不是"这个账号今天用了多少"。
2. **内存计数器**。`ConcurrentHashMap<userId, AtomicLong>` 加日期滚动，二十行。代价是重启清零、
   多实例各算各的——而"预算是硬上限"这条性质恰好要求它跨重启成立。
3. **账本落库 + 轮边界拦 + 全局信号量**：计数写 `claw4j_run.agent_usage_window`（按人一行，
   SQL 里 `+=`），轮入口查一次决定放不放行，另配一个信号量管同时在跑的轮数。撞线回一句话，
   不抛异常。

## 裁决

选 3。两件事各一张票。

**一、账号级每日 token 上限**（`claw4j.quota.tokens-per-user-per-day`，默认 `0` = 不限）。

- **账本**：`claw4j_run.agent_usage_window(principal, window_started_at, tokens_used, updated_at)`，
  一人一行。**没有 `day` 这种"算好的逻辑日"列**：边界是读时算的——`window_started_at` 是事实，
  `tokens_used` 是这一窗口的累计，换窗口由 `claw4j.quota.at-hour`（默认 4）+ `claw4j.quota.zone`
  （默认 `Asia/Shanghai`）在每次读/写时现算。
- **扣在轮边界，不扣在模型层**：框架的 `ToolCallingAdvisor` 用 `UsageAccumulator` 把一次工具循环里
  每一轮的 usage 累加进**最终那条 `ChatResponse`**（同步与流式同一套，源码 `adviseCall`/`internalStream`），
  所以轮边界拿到的那一份就是这一轮的总账。这一点是查过框架源码才敢写的：账如果在模型层记，
  反而拿不到身份——`toolContext` 存活在 `ChatClientRequest` 里，不随 `ChatOptions` 走到 `ChatModel`。
- **进门先问、出门再扣**：撞线的轮不调模型，直接回一句话（不抛异常——抛了会被通道当 500，
  用户看到的是"系统坏了"，而不是"今天用完了"）。
- **拿不到 usage 就不扣，但要说出来**：假模型、部分兼容实现、流式没开 `include_usage` 都会给 0。
  记 0 会让人以为不花钱；估算会让账单口径不可信。所以这一类单独计数（`claw4j.quota.unmeasured`），
  额度到得晚一点，但每一笔都是真的。
- **库读不到/写不进就放行**：与 A04 同一个判断——管不住的失败姿势是"这一轮少记一笔"，
  不是"把用户的活停了"。失败计 `claw4j.quota.errors`。

**表为什么长这样（对齐 OpenClaw）**。它记用量的那一套是"存事实、边界算"：
会话条目存 `sessionStartedAt` 与累计的 `totalTokens`，"这一段过期没有"由
`resolveDailyResetAtMs(now, atHour)` 每次读时现算
（`packages/gateway-protocol/src/schema/sessions-goal.ts:7-32`、
`src/config/sessions/reset-policy.ts:94-104`）；额度本身挂在目标上，字段是
`tokenBudget` / `tokensUsed` / `tokenStart`，状态里专门有一个 `budget_limited`。
本仓 ADR-0026 吃过一次反过来的亏：存"按当时 at-hour 算好的逻辑日"，改了 at-hour 或时区之后
旧行不会重算，该过期的段被判成新鲜。所以这张表两列是**起点 + 累计**，没有日界列。

**与它不同的地方也得说清**：它的额度是**目标**的属性，这里是**账号**的属性。目标那一层在本仓
2026-11-25 随会话身份层下线了（`docs/design/session-memory.md`「会话目标与额度：已下线」、
ADR-0025 修订），没有 goal 可挂。取的是它记用量的形状，不是它挂载的实体；等目标回来时，
账号额度与目标额度是两个名字、两套账，不再合成一个 `budget`。

**二、全局并发上限**（`claw4j.quota.max-concurrent-turns`，库内默认 `0` = 不限，`application.yml` 里配 32）。

- 一个信号量罩在 `reply` / `stream` / `launch` 三条入口上，位子拿不到就回同一句"现在有点忙"
  （与 lane 忙同一句话：用户分不出"这段对话在跑"与"整机在忙"，也不需要分）。
- 位置在 `ConversationLane` **之外**：先拿全局位、再进会话锁。反过来的话，一堆人在会话锁上排队时
  会把全局位占满，等于把"排队"变成了"占坑"。
- 定时任务也过这道闸：它照样吃模型调用，凭什么不算并发。

## 与 OpenClaw 的对照（2026-12-02 重核源码）

上一节讲了"额度挂哪儿"的不同。这里补"窗口怎么算"的那一半，因为 config 的名字与这件事有关。

| 它那条机制（`src/config/sessions/reset-policy.ts`） | 我们现在 | 结论 |
| --- | --- | --- |
| `session.reset = { mode: "none" \| "daily" \| "idle", atHour, idleMinutes }`，`atHour` 默认 4 | `claw4j.quota.at-hour`，默认 4 | 每日窗口就是它的 `mode: "daily"`；`atHour` 同名、同默认值 |
| 不配 `reset` → `DEFAULT_RESET_MODE = "none"` → 从不重置 | 不配额度（`0`）→ 从不限额，也就没有窗口 | 默认行为一致：两边都是"不配就什么都不发生" |
| `resolveDailyResetAtMs(now, atHour)`：取今天那个 `atHour`，没到就退到昨天 | `JdbcTokenBudget#windowStart()` 同一算法 | 一致。ADR-0026 那次判据读反，读的就是这个方法 |
| `atHour` 越界夹到 0–23（`normalizeResetAtHour`） | 越界回落默认 4 | 不改。两边都不按错值算，改它只是换一种错法 |
| 边界按 gateway 宿主机本地时间算（`new Date(now).setHours(...)`） | 显式 `claw4j.quota.zone`，默认 `Asia/Shanghai` | 不照。容器默认 UTC，按宿主机时间会把晚上八点后的用量算进另一个窗口 |
| `mode: "idle"` + `idleMinutes` | 无 | 不做。idle 判的是**会话新鲜度**（多久没交互），额度没有对应语义；加一个只有一档可用的开关就是 Speculative Generality |

**一处结论要纠正**：`tokens-per-user-per-day` 这个名字不是偏差——OpenClaw 自己就把这条叫
`mode: "daily"` + `atHour: 4`，一个跑在 04:00→04:00 的"日"。先前以为"per-day"暗示自然日、
要与窗口语义脱钩，是把它的 `daily` 读成了"日历日"。真正说错的是**给用户看的文案**
（`TokenQuota#OVER_QUOTA_REPLY` 曾写"按自然日重置"），那一处已改；配置键不用动。

## 代价

- **多一张表、多一次写**：每轮一次 `insert ... on conflict do update`，与审计一轮两条 insert
  同一量级。表是就地重置（一人一行），不留历史——要"上个月花了多少"的归因，看
  `claw4j.model.tokens`（按 `route` / `role` 分维度），那里才是账单口径。
- **账是"这一轮的总量"，不是"这一次调用的量"**：需要按调用归因时它给不了，得回头看
  `claw4j.model.tokens` 那个指标。这是刻意选的——预算管的是"这个账号今天花了多少"。
- **默认是关的**（`0`）。这个数取决于合同与预算，拍一个默认值会让第一天上线的用户撞线；
  开关本身就是"要不要限"的那个决定。并发那一条在 `application.yml` 里配了 32，与流式池的
  `maxPoolSize` 同数：池已经允许 32 条在跑，信号量不该比它更松。
- **流式的 usage 依赖供应商**：多数厂商要显式开 `include_usage` 才在末帧带 usage。
  没带的时候这一轮不扣，只记 `unmeasured`——账会偏少。要精确得自己去数 token，那是另一件事。
- **单实例假设被打破了一半**：账本跨实例共享（SQL 原子 `+=`），但**并发信号量是进程内的**。
  多实例部署时全局上限实际是"每实例 N"。这条写在这里，不假装它是集群级的。

## 不做

- **不做目标（goal）级额度**：那是 ADR-0027 决定五的原始意图，前提是先有 goal 这个实体
  （现在没有）。账号级额度与它不冲突：一个管"这个人今天能用多少"，一个管"这件事还能烧多少"。
  两套口径同时存在时必须各叫各的名字，别再合成一个 `budget`。
- **不做追加额度接口**：撞线后怎么加、加给谁、要不要审批，是一张独立的票（会用到审批那条链）。
- **不做按模型/按角色的分别配额**：`claw4j.model.tokens` 已按 `route` 与 `role` 分开，
  真要按角色限，先有真实分布再说。
- **不改 `RetryBudget`**：重试上限是"一次失败最多试几次"，与"今天一共能用多少"正交。

## 退场条件

- 若 `agent_usage_window` 的写成为热点（同一用户高频短轮），改成"进程内累加 + 定时落库"，
  代价是崩溃时丢最后几秒的账。
- 若多实例部署成为常态且集群级并发真的需要，把信号量换成基于账本表的租约（`select ... for update`
  或 advisory lock），代价是每一轮多一次库交互。
- 若供应商普遍不在流式末帧给 usage（`unmeasured` 长期占多数），说明这条账在流式场景不可用，
  改成在 `MeteredChatModel` 那一层按调用记（那里拿得到 usage，代价是拿不到身份，只能记总量）。
