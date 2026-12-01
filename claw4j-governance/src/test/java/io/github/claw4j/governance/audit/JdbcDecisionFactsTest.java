package io.github.claw4j.governance.audit;

import io.github.claw4j.governance.PostgresDb;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 审批与执行的交接表：批了的那一条，只交给「同一次执行、同一份参数」的那一趟，取走即删。
 *
 * <p>这张表是「批了但模型没重发」与「模型换一份参数想蹭这次批准」之间的那道缝，所以
 * 取走的语义必须是<b>一次性</b>——`delete … returning` 那句话改坏了，表现是第二次执行悄悄拿到
 * 上一次的批准，而没有任何一行日志。
 */
@DisplayName("审批交接：一次性、按三格对齐、按时清")
class JdbcDecisionFactsTest {

    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(PostgresDb.IMAGE);

    private static JdbcTemplate jdbc;

    private JdbcDecisionFacts facts;

    @BeforeAll
    static void startDatabase() {
        POSTGRES.start();
        jdbc = PostgresDb.migrate(POSTGRES);
    }

    @BeforeEach
    void setUp() {
        jdbc.execute("truncate claw4j_run.execution_decision_fact");
        facts = new JdbcDecisionFacts(jdbc);
    }

    @Test
    @DisplayName("记一条再取走：取到的是那个审批编号，第二次取就没了")
    void takeIsOneShot() {
        facts.grant("exec-1", "Bash", "digest-1", "ap-1");

        assertThat(facts.take("exec-1", "Bash", "digest-1")).isEqualTo("ap-1");
        assertThat(facts.take("exec-1", "Bash", "digest-1"))
                .as("取走即删：同一份批准不能被第二趟用掉").isNull();
    }

    @Test
    @DisplayName("三格任意一格对不上就取不到：换个参数想蹭这次批准是不行的")
    void nothingIsTakenWhenAnyKeyDiffers() {
        facts.grant("exec-1", "Bash", "digest-1", "ap-1");

        assertThat(facts.take("exec-2", "Bash", "digest-1")).isNull();
        assertThat(facts.take("exec-1", "Read", "digest-1")).isNull();
        assertThat(facts.take("exec-1", "Bash", "digest-2")).isNull();
        assertThat(facts.take("exec-1", "Bash", "digest-1"))
                .as("三次都没取中，原样的那份还留着").isEqualTo("ap-1");
    }

    @Test
    @DisplayName("缺任何一格就不写也不取：空键的交接谁都对不上")
    void blankKeysAreIgnored() {
        facts.grant(" ", "Bash", "digest-1", "ap-1");
        facts.grant("exec-1", null, "digest-1", "ap-1");
        facts.grant("exec-1", "Bash", "digest-1", "  ");

        assertThat(facts.take(null, "Bash", "digest-1")).isNull();
        assertThat(jdbc.queryForObject("select count(*) from claw4j_run.execution_decision_fact",
                Integer.class)).isZero();
    }

    @Test
    @DisplayName("按年龄清：只清过期的那些，返回清掉的条数")
    void pruneRemovesOnlyWhatIsOld() {
        facts.grant("exec-old", "Bash", "digest-1", "ap-1");
        jdbc.update("update claw4j_run.execution_decision_fact"
                + " set created_at = now() - interval '2 hours' where execution_id = 'exec-old'");
        facts.grant("exec-new", "Bash", "digest-2", "ap-2");

        assertThat(facts.prune(Duration.ofHours(1))).isEqualTo(1);
        assertThat(facts.take("exec-old", "Bash", "digest-1")).isNull();
        assertThat(facts.take("exec-new", "Bash", "digest-2"))
                .as("还在窗口里的那条不许动").isEqualTo("ap-2");
    }

    @Test
    @DisplayName("定时清那一档用的是一小时，且不抛")
    void pruneStaleUsesAnHour() {
        facts.grant("exec-old", "Bash", "digest-1", "ap-1");
        jdbc.update("update claw4j_run.execution_decision_fact"
                + " set created_at = now() - interval '2 hours'");

        facts.pruneStale();

        assertThat(jdbc.queryForObject("select count(*) from claw4j_run.execution_decision_fact",
                Integer.class)).isZero();
    }
}
