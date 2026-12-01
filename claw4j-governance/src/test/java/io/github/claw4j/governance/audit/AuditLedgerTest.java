package io.github.claw4j.governance.audit;

import io.github.claw4j.domain.principal.Principal;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 账本这一层：什么该写、什么该跳过、写不进去怎么记账。
 *
 * <p>用不着 Postgres：{@link AuditLedger} 只调 {@code jdbc.update(...)}，所以这里给一个记录参数、
 * 能返回任意行数的替身。SQL 本身由迁移脚本与真机保证，这一份验的是<b>判断</b>——哪些事件落得下去、
 * 落不下时计数记在哪。
 */
class AuditLedgerTest {

    private final RecordingJdbc jdbc = new RecordingJdbc();

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

    private static AuditEvent.Scope scope() {
        return AuditEvent.Scope.of("exec-1", "session-a", new Principal("zhang"), "http");
    }

    private static AuditEvent.Scope scopeless() {
        return AuditEvent.Scope.empty();
    }

    private double count(String name) {
        var counter = this.registry.find(name).counter();
        return counter == null ? 0.0 : counter.count();
    }

    @Test
    @DisplayName("关掉时一行都不写，也不计数")
    void disabledLedgerWritesNothing() {
        new AuditLedger(this.jdbc, this.registry, false).record(AuditEvent.runStarted(scope()));

        assertThat(this.jdbc.rows()).isEmpty();
        assertThat(this.registry.getMeters()).isEmpty();
    }

    @Test
    @DisplayName("运行事件没有执行编号就跳过：那行按 executionId 永远命中不了")
    void eventsWithoutExecutionIdAreSkipped() {
        new AuditLedger(this.jdbc, this.registry).record(AuditEvent.runStarted(scopeless()));

        assertThat(this.jdbc.rows()).isEmpty();
        assertThat(count(AuditLedger.SKIPPED)).isEqualTo(1.0);
    }

    @Test
    @DisplayName("消息事件没有执行编号照样写：入站可能在开跑之前就结束了")
    void messageEventsSurviveWithoutExecutionId() {
        AuditEvent event = AuditEvent.inboundMessage(scopeless(), AuditStatus.SUCCEEDED, null,
                new AuditEvent.Message(io.github.claw4j.domain.audit.MessageDirection.INBOUND,
                        io.github.claw4j.domain.audit.MessageOutcome.COMPLETED, null, "dm", "push",
                        null, 12, 1, "user", null, null, "msg-1", null),
                "msg-1");

        new AuditLedger(this.jdbc, this.registry).record(event);

        assertThat(this.jdbc.rows()).as("消息行没有执行编号也该落库").hasSize(1);
        assertThat(count(AuditLedger.SKIPPED)).isZero();
    }

    @Test
    @DisplayName("工具事件落库时带上工具名、指纹与通道为空")
    void toolEventsCarryTheirOwnColumns() {
        new AuditLedger(this.jdbc, this.registry)
                .record(AuditEvent.toolStarted(scope(), "call-1", "querySales", "sha256:abc"));

        assertThat(this.jdbc.rows()).hasSize(1);
        List<Object> bound = this.jdbc.rows().getFirst();
        assertThat(bound).as("工具名与指纹都要落到自己的列上").contains("querySales", "sha256:abc");
        assertThat(bound)
                .as("通道只属于消息行，工具行必须是 null（库里有 check 钉着）")
                .doesNotContain("http");
    }

    @Test
    @DisplayName("写入返回 0 说明这条已经有了：计重复，不算错误")
    void zeroRowsMeansDuplicate() {
        this.jdbc.result = 0;

        new AuditLedger(this.jdbc, this.registry).record(AuditEvent.runStarted(scope()));

        assertThat(count(AuditLedger.DUPLICATES)).isEqualTo(1.0);
        assertThat(count(AuditLedger.WRITE_ERRORS)).isZero();
    }

    @Test
    @DisplayName("写不进去只记账不抛：审计缺一行不该把一次调用打成失败")
    void writeFailureIsCountedNotThrown() {
        this.jdbc.failure = new DataAccessResourceFailureException("库连不上");

        new AuditLedger(this.jdbc, this.registry).record(AuditEvent.runStarted(scope()));

        assertThat(count(AuditLedger.WRITE_ERRORS)).isEqualTo(1.0);
    }

    @Test
    @DisplayName("清扫孤儿行与到期清理各自返回影响行数")
    void sweepsReportHowManyRowsTheyTouched() {
        AuditLedger ledger = new AuditLedger(this.jdbc, this.registry);

        this.jdbc.result = 3;
        assertThat(ledger.sweepOrphans(Duration.ofMinutes(30))).isEqualTo(3);

        this.jdbc.clear();
        this.jdbc.result = 7;
        AuditLedger.Report report = ledger.prune();
        assertThat(report.expired()).as("按保留期删的那一条").isEqualTo(7);
        assertThat(report.overLimit()).as("按行数上限删的那一条").isEqualTo(7);
        assertThat(this.jdbc.rows())
                .as("保留期、行数上限、孤儿行扫尾——三件事同一个节拍").hasSize(3);
    }

    /** 只记 SQL 与绑定参数、能返回任意行数的 {@link JdbcTemplate}。 */
    private static final class RecordingJdbc extends JdbcTemplate {

        private final List<List<Object>> rows = new ArrayList<>();

        private int result = 1;

        private RuntimeException failure;

        List<List<Object>> rows() {
            return List.copyOf(this.rows);
        }

        void clear() {
            this.rows.clear();
        }

        @Override
        public int update(String sql, Object... args) {
            if (this.failure != null) {
                throw this.failure;
            }
            this.rows.add(java.util.Arrays.asList(args));
            return this.result;
        }

        /** 不带绑定参数的那几条（行数上限那条就是），Java 会挑这个重载而不是上面那个。 */
        @Override
        public int update(String sql) {
            if (this.failure != null) {
                throw this.failure;
            }
            this.rows.add(List.of());
            return this.result;
        }
    }
}
