-- 账号级的 token 用量账本（ADR-0059）。
--
-- 形状对齐 OpenClaw 记用量的那一套：**存事实，边界读时算**。
-- 它的会话条目存 `sessionStartedAt` 加 `totalTokens`，"这一段过期没有"由
-- `resolveDailyResetAtMs(now, atHour)` 每次读时现算（`gateway-protocol/src/schema/sessions-goal.ts`、
-- `src/config/sessions/reset-policy.ts:94-104`）。所以这里没有 `day` 这种"算好的逻辑日"列：
-- 那样改了 at-hour 或时区之后旧行不会重算，该过期的段会判成新鲜——本仓 ADR-0026 已经吃过一次。
--
-- 与 OpenClaw 的差别：它的额度挂在**目标**（`tokenBudget` / `tokensUsed` / `budget_limited`），
-- 这里挂的是**账号**。目标那一层在本仓 2026-11-25 随会话身份层下线
-- （docs/design/session-memory.md「会话目标与额度：已下线」），所以取的是它记用量的形状，
-- 不是它挂载的实体。
--
-- 一行一个用户，没有历史行：换窗口是**就地重置**，不是追加一行。要"上个月花了多少"这种
-- 归因，得另外有账（`claw4j.model.tokens` 指标按 route/role 分维度，那里才是账单口径）。
create table if not exists claw4j_run.agent_usage_window (
    -- 用户标识（原文）。与会话键里的 owner 同一个值（SessionKeys#ownerOf）。
    principal         text        primary key,
    -- 当前额度窗口的起点（事实）。换窗口的小时数由 claw4j.quota.at-hour 决定，默认 4 点——
    -- 与 OpenClaw 的 sessions.reset.atHour 同值：那是一个"人还在睡"的时刻，跨夜的那场对话
    -- 不会被劈成两半。
    window_started_at timestamptz not null,
    -- 这一窗口内的累计 token 数。写入一律走 `case when 行上的起点 >= 这一笔的起点` 的 upsert：
    -- 起点更新就整行重置，否则累加。不做"读出来加一遍再写回"——后者并发时用旧值覆盖新值。
    tokens_used       bigint      not null default 0,
    updated_at        timestamptz not null default now()
);
