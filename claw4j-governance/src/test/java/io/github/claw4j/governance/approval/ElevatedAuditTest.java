package io.github.claw4j.governance.approval;

import io.github.claw4j.domain.principal.Elevation;
import io.github.claw4j.domain.principal.Principal;
import io.github.claw4j.governance.PostgresDb;
import io.github.claw4j.governance.audit.AuditAction;
import io.github.claw4j.governance.audit.AuditEvent;
import io.github.claw4j.governance.audit.AuditLedger;
import io.github.claw4j.governance.audit.AuditStatus;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 提权切换要留痕（ADR-0068 裁决二）。
 *
 * <p>为什么不能只打一行日志：要回答"谁在什么时候把审批关过"，而这个答案必须和被拦、被批的记录
 * 在同一个账本里——拆成两处，查的时候要拼。
 *
 * <p>第三条用例要真库：那张表是三处 check 约束的<b>闭合词表</b>，扩漏一处，第一行
 * {@code elevated.changed} 就写不进去，而症状是"切换成功、审计没有"——不报错。
 */
@DisplayName("提权：切换写审计")
class ElevatedAuditTest {

    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(PostgresDb.IMAGE);

    private static JdbcTemplate jdbc;

    @BeforeAll
    static void startDatabase() {
        POSTGRES.start();
        jdbc = PostgresDb.migrate(POSTGRES);
    }

    @Test
    @DisplayName("一次切换落一行：人、会话、从哪档到哪档、到几点失效")
    void writesOneRowPerChange() {
        List<AuditEvent> written = new ArrayList<>();
        Instant until = Instant.parse("2026-12-03T05:10:00Z");

        new ElevatedAuditSink(written::add).changed(new Principal("zhang"), "claw4j:user:zhang",
                Elevation.OFF, Elevation.FULL, until);

        assertThat(written).singleElement().satisfies(event -> {
            assertThat(event.action()).isEqualTo(AuditAction.ELEVATED_CHANGED);
            assertThat(event.status()).as("改动落定了才写，没有「尝试中」这一半").isEqualTo(AuditStatus.SUCCEEDED);
            assertThat(event.scope().requestedBy()).isEqualTo("zhang");
            assertThat(event.scope().sessionKey()).isEqualTo("claw4j:user:zhang");
            assertThat(event.scope().executionId())
                    .as("没有执行编号的行会被账本直接跳过（那条不变式是有意的），所以自己生成一个")
                    .startsWith("elevated:")
                    .hasSizeGreaterThan("elevated:".length());
            assertThat(event.detail())
                    .as("从哪档到哪档、到几点失效：这三样是事后追责时要看的")
                    .contains("off->full")
                    .contains("2026-12-03T05:10:00Z");
        });
    }

    @Test
    @DisplayName("不在名单里的尝试：命令回绝，且没有行可写")
    void deniedAttemptLeavesNoRow() {
        // 名单空 = 谁都不许（默认部署就是这样）
        Elevations elevations = new Elevations(ElevatedProperties.defaults(), Clock.systemUTC());

        ElevatedCommand.Result result = ElevatedCommand.execute(
                new ElevatedCommand.Invocation(Elevation.FULL, "full"), elevations,
                new Principal("zhang"), "claw4j:user:zhang");

        assertThat(result.changed())
                .as("changed=false 是调用方不写审计的判据；拒不是「改成了 off」，是一件事都没发生")
                .isFalse();
        assertThat(result.message()).contains("提权");
        assertThat(elevations.level("claw4j:user:zhang")).isEqualTo(Elevation.OFF);
    }

    @Test
    @DisplayName("这行真能写进审计表：三处 check 都扩到了")
    void theRowSurvivesTheCheckConstraints() {
        AuditLedger ledger = new AuditLedger(jdbc, null);
        Instant until = Instant.now().plus(Duration.ofMinutes(30));

        new ElevatedAuditSink(ledger).changed(new Principal("zhang"), "claw4j:user:zhang",
                Elevation.ON, Elevation.FULL, until);

        List<String> actions = jdbc.queryForList(
                "select action from claw4j_run.audit_event where kind = 'elevated'", String.class);
        assertThat(actions)
                .as("漏扩 kind / action / action_status 任何一处，这里会是空的——而切换本身不报错")
                .containsExactly("elevated.changed");

        String detail = jdbc.queryForObject(
                "select detail from claw4j_run.audit_event where action = 'elevated.changed'", String.class);
        assertThat(detail).contains("on->full").contains(until.toString());
    }
}
