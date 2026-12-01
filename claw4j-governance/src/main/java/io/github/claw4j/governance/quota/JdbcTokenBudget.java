package io.github.claw4j.governance.quota;

import io.github.claw4j.domain.port.TokenBudget;
import io.github.claw4j.domain.principal.Principal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;

/**
 * 按人记账的 token 额度（ADR-0059）。
 *
 * <p>形状照 OpenClaw 记用量的那一套：<b>存事实，边界读时算</b>。它记的是
 * {@code sessionStartedAt} 加上累计的 {@code tokensUsed}，"这一段过期没有"由
 * {@code resolveDailyResetAtMs(now, atHour)} 在每次读的时候现算
 * （{@code packages/gateway-protocol/src/schema/sessions-goal.ts:7-32}、
 * {@code src/config/sessions/reset-policy.ts:94-104}）。本仓 ADR-0026 吃过一次反过来的亏：
 * 存"按当时的 at-hour 算好的逻辑日"，改了 at-hour 或时区之后旧行不会重算，跨过边界的那一段
 * 该过期却判新鲜。所以这里两列是 {@code window_started_at}（事实）与 {@code tokens_used}（累计），
 * 没有 {@code day} 这一列。
 *
 * <p><b>与 OpenClaw 的不同处说清楚</b>：它的额度挂在目标（goal）上（{@code tokenBudget} /
 * {@code tokensUsed} / {@code budget_limited} 状态），这里挂的是<b>账号</b>——目标那一层在本仓
 * 2026-11-25 随会话身份层下线了（{@code docs/design/session-memory.md}「会话目标与额度：已下线」）。
 * 取的是它记用量的形状，不是它挂载的实体。
 *
 * <p>换窗口不需要定时任务：{@code charge} 的那条 upsert 里带着判定——写入时算出的窗口起点比
 * 行上的新，就整行重置成这一笔；否则累加。读的时候同理，旧窗口的行按 0 算。两处都是同一条规则，
 * 所以不存在"到点没跑任务，额度就不换"这种事。
 *
 * <p>失败姿势：读不出来放行、写不进去不抛。理由与 {@code AuditLedger} 同一条——管不住的失败姿势
 * 是"这一轮少记一笔"，不是"把用户的活停了"。两次失败都只写日志，由调用方的计数器暴露。
 */
public final class JdbcTokenBudget implements TokenBudget {

    private static final Logger log = LoggerFactory.getLogger(JdbcTokenBudget.class);

    /**
     * 累加一句，同时处理"跨窗口"。
     *
     * <p>三处 {@code case} 判的是同一件事：行上的窗口起点与这一笔算出的起点谁新。
     * 新的（行更旧）就整行重置，相等或行更新就累加——把重置写进 upsert 而不是先读后写，
     * 是因为后者在并发下会用旧值覆盖新值，额度会凭空变多。
     *
     * <p>写回自己时带全限定名 {@code claw4j_run.agent_usage_window}：不带的话
     * {@code tokens_used = tokens_used + ...} 的左值会被当成常量列。
     */
    private static final String CHARGE = """
            insert into claw4j_run.agent_usage_window (principal, window_started_at, tokens_used)
            values (?, ?, ?)
            on conflict (principal) do update
               set tokens_used = case
                       when claw4j_run.agent_usage_window.window_started_at >= excluded.window_started_at
                       then claw4j_run.agent_usage_window.tokens_used + excluded.tokens_used
                       else excluded.tokens_used end,
                   window_started_at = case
                       when claw4j_run.agent_usage_window.window_started_at >= excluded.window_started_at
                       then claw4j_run.agent_usage_window.window_started_at
                       else excluded.window_started_at end,
                   updated_at = now()""";

    /**
     * 这一窗口用了多少。行比窗口旧就算 0——"过期"这件事不在写的时候定格，
     * 否则改了 at-hour 或时区之后旧行永远醒不过来（ADR-0026 的教训）。
     */
    private static final String SPENT = """
            select case when window_started_at >= ? then tokens_used else 0 end
              from claw4j_run.agent_usage_window
             where principal = ?""";

    private final JdbcTemplate jdbc;

    private final QuotaProperties properties;

    private final Clock clock;

    /**
     * @param jdbc 主连接池，必填
     * @param properties 上限、时区与换窗口的小时，必填
     */
    public JdbcTokenBudget(JdbcTemplate jdbc, QuotaProperties properties) {
        this(jdbc, properties, Clock.systemUTC());
    }

    /**
     * @param jdbc 主连接池，必填
     * @param properties 上限、时区与换窗口的小时，必填
     * @param clock 时间来源；测试用它把"现在"钉住
     */
    public JdbcTokenBudget(JdbcTemplate jdbc, QuotaProperties properties, Clock clock) {
        this.jdbc = jdbc;
        this.properties = properties;
        this.clock = clock;
    }

    @Override
    public boolean enabled() {
        return properties.quotaEnabled();
    }

    @Override
    public boolean allows(Principal principal) {
        if (!enabled() || principal == null) {
            return true;
        }
        try {
            Long spent = jdbc.queryForObject(SPENT, Long.class, windowStartForJdbc(), principal.userId());
            return spent == null || spent < properties.tokensPerUserPerDay();
        }
        catch (DataAccessException failure) {
            // 读不到就放行：库抖一下不该让所有人收到"额度用完了"。
            log.warn("查不到这个窗口的 token 用量，这一轮放行：user={}", principal.userId(), failure);
            return true;
        }
    }

    @Override
    public void charge(Principal principal, long tokens) {
        if (!enabled() || principal == null || tokens <= 0) {
            return;
        }
        try {
            jdbc.update(CHARGE, principal.userId(), windowStartForJdbc(), tokens);
        }
        catch (DataAccessException failure) {
            // 账写不进去不该把这一轮的回答一起带走。
            log.warn("token 记账写不进去，这一轮少记一笔：user={} tokens={}",
                    principal.userId(), tokens, failure);
            return;
        }
    }

    /**
     * 当前额度窗口的起点。
     *
     * <p>算法照 OpenClaw 的 {@code resolveDailyResetAtMs}：取"今天 at-hour"，如果现在还没到，
     * 就退到昨天那个 at-hour。业务时区取 {@link QuotaProperties#zone()}——容器默认 UTC，
     * 用 JVM 时区会让晚上八点之后的用量落进另一个窗口。
     *
     * @return 当前窗口的起点时刻
     */
    Instant windowStart() {
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), properties.zone());
        LocalDateTime boundary = LocalDate.from(now).atTime(properties.atHour(), 0);
        if (now.isBefore(boundary)) {
            boundary = boundary.minusDays(1);
        }
        return boundary.atZone(properties.zone()).toInstant();
    }

    /**
     * 同一个起点的 JDBC 参数形式。
     *
     * <p>用 {@code OffsetDateTime} 而不是 {@code java.sql.Timestamp}：后者绑上去是 {@code timestamp}
     * （不带时区），与列上的 {@code timestamptz} 比较时会按连接的会话时区隐式转换，而那取决于服务端
     * 配置——同一个值在两台机器上会算出不同的边界。
     *
     * @return 带 UTC 偏移的起点
     */
    private OffsetDateTime windowStartForJdbc() {
        return OffsetDateTime.ofInstant(windowStart(), ZoneOffset.UTC);
    }
}
