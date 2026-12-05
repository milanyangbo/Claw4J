package io.github.claw4j.agent.session;

import java.time.Instant;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.session.Session;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 会话 metadata 里那几个键的读写口径。
 *
 * <p>这里最值钱的一条是 {@link #withTitleKeepsTheOtherEntries()}：{@code SessionRepository#save}
 * 的契约是"其余 metadata 字段被替换"，只带标题不带 owner，那条会话就从所有人的列表里消失了
 * ——而且不报错，只是"聊过的会话不见了"。
 */
class SessionMetadataTest {

    @Test
    @DisplayName("归属：从 metadata 里读，缺了就是空串")
    void ownerComesFromMetadata() {
        Session owned = session(Map.of(SessionMemoryConfiguration.OWNER_ATTRIBUTE, "d3"));
        Session anonymous = session(Map.of());

        assertThat(SessionMetadata.ownerOf(owned)).isEqualTo("d3");
        assertThat(SessionMetadata.ownerOf(anonymous)).isEmpty();
    }

    @Test
    @DisplayName("标题：有就用（去空白），空白与缺失都回 null，让调用方回落到派生标题")
    void titleIsNullWhenAbsentOrBlank() {
        assertThat(SessionMetadata.titleOf(session(Map.of(SessionMetadata.TITLE_ATTRIBUTE, " 十一月对账 "))))
                .isEqualTo("十一月对账");
        assertThat(SessionMetadata.titleOf(session(Map.of(SessionMetadata.TITLE_ATTRIBUTE, "   "))))
                .isNull();
        assertThat(SessionMetadata.titleOf(session(Map.of()))).isNull();
    }

    @Test
    @DisplayName("换标题：其余 metadata 一个都不丢")
    void withTitleKeepsTheOtherEntries() {
        Session original = session(Map.of(
                SessionMemoryConfiguration.OWNER_ATTRIBUTE, "d3",
                "tag", "reconcile"));

        Map<String, Object> merged = SessionMetadata.withTitle(original, "十一月对账");

        assertThat(merged)
                .containsEntry(SessionMetadata.TITLE_ATTRIBUTE, "十一月对账")
                .containsEntry(SessionMemoryConfiguration.OWNER_ATTRIBUTE, "d3")
                .containsEntry("tag", "reconcile");
        assertThat(original.metadata())
                .as("原来那份不被就地改：它是框架交出来的不可变值")
                .doesNotContainKey(SessionMetadata.TITLE_ATTRIBUTE);
    }

    private static Session session(Map<String, Object> metadata) {
        return Session.builder()
                .id("claw4j:user:d3:http:http:web-1")
                .createdAt(Instant.parse("2026-12-05T10:00:00Z"))
                .metadata(metadata)
                .build();
    }
}
