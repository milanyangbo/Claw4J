package io.github.claw4j.agent;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 启动期探一次表（ADR-0066 票 03）：要落库却落不进去，就别启动。
 *
 * <p>「不装数据库也能启动」原来靠 Hikari 懒连接撑着：{@code persistence.enabled} 默认 true、
 * 库没起也能起来，第一条 SQL 才炸。而那条 SQL 可能出现在第一次审批、第一次审计，甚至第一轮问答——
 * 那时离「配置错了」已经很远。探一次表把这个错误拉回启动时。
 *
 * <p>只看表在不在，不看列对不对：库是旧版本、表在但缺列时，仍然要等第一条 SQL。
 */
final class SchemaPresence implements InitializingBean {

    /** 持久化这一层活着必须有的表。顺序即报错时的顺序。 */
    static final List<String> REQUIRED_TABLES = List.of(
            "claw4j_run.audit_event",
            "claw4j_run.approval_request",
            "claw4j_run.agent_schedule",
            "claw4j_run.agent_usage_window",
            "claw4j_run.prompt_archive");

    private final JdbcTemplate jdbc;

    SchemaPresence(JdbcTemplate jdbc) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
    }

    @Override
    public void afterPropertiesSet() {
        List<String> present = new ArrayList<>();
        for (String table : REQUIRED_TABLES) {
            String found = jdbc.queryForObject("select to_regclass(?)", String.class, table);
            if (found != null) {
                present.add(table);
            }
        }
        List<String> missing = missing(Set.copyOf(present), REQUIRED_TABLES);
        if (!missing.isEmpty()) {
            throw new IllegalStateException("claw4j.persistence.enabled=true，但库里缺这几张表："
                    + missing + "。审计、审批、定时任务、额度、提示词存档都要它们。"
                    + "要么打开迁移（spring.flyway.enabled=true），要么先把迁移跑一遍；"
                    + "确实不要这一层就显式配 claw4j.persistence.enabled=false。");
        }
    }

    /**
     * 判定本身：哪些必填表不在。
     *
     * <p>抽成纯函数是为了不连库也能验——判错方向会让每个没跑迁移的部署都起不来。
     *
     * @param present  库里查到的表名
     * @param required 必需的表名
     * @return 缺的表名，按 required 的顺序
     */
    static List<String> missing(Set<String> present, List<String> required) {
        return required.stream().filter(table -> !present.contains(table)).toList();
    }
}
