package io.github.claw4j.governance.prompt;

import io.github.claw4j.governance.PostgresDb;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 提示词存档在真库上的行为（ADR-0063）。
 *
 * <p>为什么起容器：这张表的行为一半在 SQL 里——覆盖写的那句 {@code on conflict}、清理的
 * "比第 N 新的还旧"，拿假的 {@code JdbcTemplate} 只能断言"传了几个参数"。
 */
class JdbcPromptArchiveTest {

    private static PostgreSQLContainer<?> postgres;

    private static JdbcTemplate jdbc;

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
    void clear() {
        jdbc.update("delete from claw4j_run.prompt_archive");
    }

    private static JdbcPromptArchive archive(int maxRows) {
        return new JdbcPromptArchive(jdbc,
                new PromptArchiveProperties(true, Duration.ofDays(30), maxRows));
    }

    @Test
    @DisplayName("同一个执行编号覆盖写：一轮工具循环只留一行")
    void sameExecutionIdOverwrites() {
        JdbcPromptArchive archive = archive(100);

        archive.archive("exec-1", "第一轮：带工具调用的那次");
        archive.archive("exec-1", "最后一轮：给出最终答案的那次");

        assertThat(jdbc.queryForObject(
                "select count(*) from claw4j_run.prompt_archive where execution_id = 'exec-1'",
                Integer.class))
                .as("追加的话行数会随工具轮数翻倍，而多出来的那些没人会读")
                .isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "select prompt from claw4j_run.prompt_archive where execution_id = 'exec-1'",
                String.class))
                .isEqualTo("最后一轮：给出最终答案的那次");
    }

    @Test
    @DisplayName("清理按保留期删旧行，新行留着")
    void pruneRemovesExpiredRows() {
        jdbc.update("insert into claw4j_run.prompt_archive (execution_id, prompt, prompt_chars, created_at)"
                + " values ('old', '老的一条', 4, now() - interval '31 days')");
        jdbc.update("insert into claw4j_run.prompt_archive (execution_id, prompt, prompt_chars)"
                + " values ('fresh', '新的一条', 4)");

        JdbcPromptArchive.Report report = archive(100).prune();

        assertThat(report.expired()).isEqualTo(1);
        assertThat(jdbc.queryForList("select execution_id from claw4j_run.prompt_archive", String.class))
                .containsExactly("fresh");
    }

    @Test
    @DisplayName("超过行数上限时删最旧的，留下最新的那几条")
    void pruneRemovesOldestBeyondTheLimit() {
        for (int i = 1; i <= 3; i++) {
            jdbc.update("insert into claw4j_run.prompt_archive (execution_id, prompt, prompt_chars, created_at)"
                    + " values (?, ?, 4, now() - (? * interval '1 minute'))",
                    "exec-" + i, "第 " + i + " 条", 4 - i);
        }

        JdbcPromptArchive.Report report = archive(2).prune();

        assertThat(report.overLimit()).isEqualTo(1);
        assertThat(jdbc.queryForList(
                "select execution_id from claw4j_run.prompt_archive order by execution_id", String.class))
                .containsExactly("exec-2", "exec-3");
    }

    @Test
    @DisplayName("保留期配成 0 或负数：绑定期就失败，不夹成 30 天")
    void nonPositiveRetentionFailsAtStartup() {
        assertThatThrownBy(() -> new PromptArchiveProperties(true, Duration.ZERO, 100))
                .as("夹成 30 天等于替部署改了它的保留承诺，而「配了没生效」最难查")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("retention");
        assertThatThrownBy(() -> new PromptArchiveProperties(true, Duration.ofDays(-1), 100))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PromptArchiveProperties(true, Duration.ofDays(30), 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-rows");
    }
}
