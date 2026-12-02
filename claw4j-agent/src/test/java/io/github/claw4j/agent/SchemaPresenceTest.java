package io.github.claw4j.agent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 探表只看表在不在（ADR-0066 票 03）。
 *
 * <p>判错方向会让每个没跑迁移的部署都起不来，所以把判定抽成纯函数单独钉住。
 */
class SchemaPresenceTest {

    @Test
    @DisplayName("缺几张就列几张，且按必需清单的顺序")
    void listsEveryMissingTable() {
        List<String> missing = SchemaPresence.missing(
                Set.of("claw4j_run.audit_event"),
                List.of("claw4j_run.audit_event", "claw4j_run.approval_request", "claw4j_run.agent_schedule"));

        assertThat(missing)
                .as("只报第一张的话，补完一张还要再重启一次才知道下一张")
                .containsExactly("claw4j_run.approval_request", "claw4j_run.agent_schedule");
    }

    @Test
    @DisplayName("表齐了就是空")
    void passesWhenNothingIsMissing() {
        assertThat(SchemaPresence.missing(Set.of("a", "b"), List.of("a", "b"))).isEmpty();
    }

    @Test
    @DisplayName("一张都没查到时，必需清单原样返回")
    void reportsEverythingWhenTheSchemaIsEmpty() {
        assertThat(SchemaPresence.missing(Set.of(), SchemaPresence.REQUIRED_TABLES))
                .hasSize(SchemaPresence.REQUIRED_TABLES.size());
    }
}
