package io.github.claw4j.governance.quota;

import io.github.claw4j.domain.principal.Principal;
import io.github.claw4j.governance.PostgresDb;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 额度账本在真库上的行为（ADR-0059）。
 *
 * <p>为什么起容器：被测的一半是 SQL 本身——`case when 行上的起点 >= 这一笔的起点` 那句
 * 写反了，整套就是"每天都从零开始"或者"永远不换窗口"，而拿假的 {@code JdbcTemplate} 去测，
 * 断言只能落在"传了几个参数"上。
 *
 * <p>时间用 {@link Clock#fixed} 钉住：换窗口这件事如果靠 `Thread.sleep` 等，用例会既慢又不稳，
 * 而它恰恰是本票最容易写错的一处。
 */
class JdbcTokenBudgetTest {

    private static PostgreSQLContainer<?> postgres;

    private static JdbcTemplate jdbc;

    /** 上限 1000，4 点换窗口，业务时区。 */
    private static final long LIMIT = 1000L;

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private JdbcTokenBudget budget(Instant now) {
        return new JdbcTokenBudget(jdbc, new QuotaProperties(LIMIT, 0, ZONE, 4), Clock.fixed(now, ZONE));
    }

    private static Instant at(int hour, int minute) {
        return ZonedDateTime.of(2026, 12, 1, hour, minute, 0, 0, ZONE).toInstant();
    }

    private static Principal zhang() {
        return new Principal("zhang");
    }

    @BeforeAll
    static void startDatabase() {
        postgres = new PostgreSQLContainer<>(PostgresDb.IMAGE);
        postgres.start();
        jdbc = PostgresDb.migrate(postgres);
    }

    @AfterAll
    static void stopDatabase() {
        postgres.stop();
    }

    @BeforeEach
    void clearRows() {
        jdbc.update("delete from claw4j_run.agent_usage_window");
    }

    @Test
    @DisplayName("没记过账的人放行：表里没行不等于用完了")
    void freshUserIsAllowed() {
        assertThat(budget(at(10, 0)).allows(zhang()))
                .as("新用户第一句话就被拒的话，这套东西上线当天就得回滚")
                .isTrue();
    }

    @Test
    @DisplayName("两次记账是相加，不是覆盖")
    void chargeAddsUpInsteadOfOverwriting() {
        JdbcTokenBudget budget = budget(at(10, 0));

        budget.charge(zhang(), 400);
        budget.charge(zhang(), 250);

        assertThat(spent())
                .as("先读后写在并发下就是这个形状：后一笔把前一笔盖掉，额度凭空变多")
                .isEqualTo(650L);
    }

    @Test
    @DisplayName("花到上限之后才拒：等于上限那一笔仍然放行")
    void blocksOnceTheLimitIsSpent() {
        JdbcTokenBudget budget = budget(at(10, 0));
        budget.charge(zhang(), LIMIT - 1);
        assertThat(budget.allows(zhang())).as("还差 1 个 token，没到线").isTrue();

        budget.charge(zhang(), 1);
        assertThat(budget.allows(zhang())).as("正好花完，下一轮该拦").isFalse();
    }

    @Test
    @DisplayName("跨过换窗口的时刻从零开始：起点是事实，边界读时算")
    void windowRolloverStartsFromZero() {
        // 凌晨三点五十九分用光，四点零一分就该重新有额度——这是 at-hour=4 的全部意义。
        budget(at(3, 59)).charge(zhang(), LIMIT);
        assertThat(budget(at(3, 59)).allows(zhang())).as("还没到四点").isFalse();

        assertThat(budget(at(4, 1)).allows(zhang()))
                .as("过四点之后行上的起点算「旧窗口」，读出来就是 0——不需要任何定时任务去清零")
                .isTrue();
    }

    @Test
    @DisplayName("换窗口之后记账：整行重置成这一笔，不是往上加")
    void chargeAfterRolloverResetsInsteadOfAccumulating() {
        budget(at(3, 59)).charge(zhang(), LIMIT);

        budget(at(4, 1)).charge(zhang(), 120);

        assertThat(spent())
                .as("旧窗口的 1000 不该被带进新窗口，否则额度一到点就又满了")
                .isEqualTo(120L);
    }

    @Test
    @DisplayName("上限配 0 时一次库都不碰")
    void disabledLimitWritesNothing() {
        JdbcTokenBudget off = new JdbcTokenBudget(jdbc, new QuotaProperties(0, 0, ZONE, 4),
                Clock.fixed(at(10, 0), ZONE));

        assertThat(off.enabled()).isFalse();
        off.charge(zhang(), 5000);

        assertThat(off.allows(zhang())).isTrue();
        assertThat(rows())
                .as("没开额度的部署不该为此多一次写：这条路径在生产里是常态")
                .isZero();
    }

    @Test
    @DisplayName("库读不出来时放行，不把活停了")
    void readFailureLetsTheTurnThrough() {
        JdbcTemplate broken = new JdbcTemplate(new org.springframework.jdbc.datasource.DriverManagerDataSource(
                "jdbc:postgresql://127.0.0.1:1/none", "none", "none"));
        JdbcTokenBudget budget = new JdbcTokenBudget(broken, new QuotaProperties(LIMIT, 0, ZONE, 4),
                Clock.fixed(at(10, 0), ZONE));

        assertThat(budget.allows(zhang()))
                .as("库抖一下不该让所有人收到「额度用完了」——那是把基础设施故障说成业务限制")
                .isTrue();
    }

    /** 库里记了多少。 */
    private long spent() {
        Long value = jdbc.queryForObject(
                "select tokens_used from claw4j_run.agent_usage_window where principal = 'zhang'", Long.class);
        return value == null ? 0L : value;
    }

    private int rows() {
        Integer count = jdbc.queryForObject("select count(*) from claw4j_run.agent_usage_window", Integer.class);
        return count == null ? 0 : count;
    }
}
