package io.github.claw4j.governance.prompt;

import io.github.claw4j.domain.port.PromptArchive;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.Objects;

/**
 * 整份提示词落到 {@code claw4j_run.prompt_archive}（ADR-0063）。
 *
 * <p>写入是**覆盖**：主键是执行编号，一轮工具循环里多次调模型只会留一行，最后那行是
 * "给出最终答案"那一次的输入。追加的话，表行数会随工具轮数翻倍，而多出来的那些没人会读。
 *
 * <p><b>清理与审计同口径</b>（30 天 / 10 万行）：这张表存的是业务正文，只写不删迟早变成
 * 没人敢动的包袱；而口径与审计一致，运维只需要记一套数。
 */
public class JdbcPromptArchive implements PromptArchive {

    /**
     * 覆盖写。{@code created_at} 也更新：判断"这行多旧"应该看最后一次写入，
     * 否则一轮跑很久的对话会被当成旧数据提前清掉。
     */
    private static final String UPSERT =
            "insert into claw4j_run.prompt_archive (execution_id, prompt, prompt_chars) values (?, ?, ?) "
                    + "on conflict (execution_id) do update set prompt = excluded.prompt, "
                    + "prompt_chars = excluded.prompt_chars, created_at = now()";

    /** 超过保留期就删。与审计同一写法：毫秒数乘 interval，不拼 SQL 字符串。 */
    private static final String PURGE_AGE =
            "delete from claw4j_run.prompt_archive where created_at < now() - (? * interval '1 millisecond')";

    /**
     * 超过行数上限的删掉：按 {@code created_at} 倒序排名，名次超过上限的就是要删的。
     *
     * <p>不用"比第 N 新的那条还旧"那种写法：同一时刻写入的几行会一起被留下，删完仍然超上限，
     * 下一轮又删不动——`created_at` 默认是 {@code now()}，一轮高并发里撞车的概率并不低。
     * 排名带 {@code execution_id} 兜底，名次是全序，删到正好剩上限那么多。
     */
    private static final String PURGE_OVER_LIMIT =
            "delete from claw4j_run.prompt_archive where execution_id in ("
                    + "select execution_id from ("
                    + "select execution_id, row_number() over ("
                    + "order by created_at desc, execution_id desc) as rank"
                    + " from claw4j_run.prompt_archive"
                    + ") ranked where rank > ?)";

    private static final Logger log = LoggerFactory.getLogger(JdbcPromptArchive.class);

    private final JdbcTemplate jdbc;

    private final PromptArchiveProperties properties;

    /**
     * @param jdbc       JDBC 句柄
     * @param properties 开关与保留期
     */
    public JdbcPromptArchive(JdbcTemplate jdbc, PromptArchiveProperties properties) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.properties = Objects.requireNonNull(properties, "properties");
    }

    @Override
    public void archive(String executionId, String prompt) {
        jdbc.update(UPSERT, executionId, prompt, prompt.length());
    }

    /**
     * 清一次。启动时跑不到，只有定时那一路——这张表在启动时通常是空的。
     *
     * <p>失败只 DEBUG：库短暂连不上时下一轮再说，一个后台任务反复抛栈只会把日志刷满。
     *
     * @return 这一次删掉多少，按原因分开
     */
    @Scheduled(fixedDelayString = "${claw4j.prompt-archive.prune-interval:PT1H}")
    public Report prune() {
        int expired;
        int overLimit;
        try {
            expired = jdbc.update(PURGE_AGE, properties.retention().toMillis());
            overLimit = jdbc.update(PURGE_OVER_LIMIT, properties.maxRows());
        }
        catch (RuntimeException failure) {
            log.debug("提示词存档的清理这一轮没跑成", failure);
            return new Report(0, 0);
        }
        if (expired > 0 || overLimit > 0) {
            log.info("提示词存档已清理：过期 {} 行、超上限 {} 行（保留 {} / {} 行）",
                    expired, overLimit, properties.retention(), properties.maxRows());
        }
        return new Report(expired, overLimit);
    }

    /**
     * 一次清理的结果。
     *
     * @param expired   超过保留期删掉的
     * @param overLimit 超过行数上限删掉的
     */
    public record Report(int expired, int overLimit) {
    }
}
