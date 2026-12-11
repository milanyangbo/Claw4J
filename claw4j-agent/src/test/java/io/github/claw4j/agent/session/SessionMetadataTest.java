package io.github.claw4j.agent.session;

import java.time.Instant;
import java.util.Map;

import io.github.claw4j.domain.ContextKeys;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionEvent;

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

    @Test
    @DisplayName("正文：消息上记了原话就用它，不显示知识库外壳")
    void turnPrefersRecordedUserText() {
        SessionEvent event = userEvent(shell("十一月对账怎么跑"),
                Map.of(ContextKeys.USER_TEXT, "十一月对账怎么跑"));

        assertThat(JdbcSessionQuery.visibleUserText(event)).isEqualTo("十一月对账怎么跑");
    }

    @Test
    @DisplayName("正文：旧数据没有记号，按外壳切出原话")
    void legacyShellIsUnwrapped() {
        SessionEvent old = userEvent(shell("十一月对账怎么跑"), Map.of());

        assertThat(JdbcSessionQuery.visibleUserText(old)).isEqualTo("十一月对账怎么跑");
    }

    @Test
    @DisplayName("正文：旧数据的原话里自带「问题：」分隔符，切出来仍是完整那句")
    void legacyShellKeepsDelimiterInUserText() {
        String own = "先看这张表\n\n问题：再看那张表";
        SessionEvent old = userEvent(shell(own), Map.of());

        assertThat(JdbcSessionQuery.visibleUserText(old)).isEqualTo(own);
    }

    @Test
    @DisplayName("正文：用户自己写的就是「问题：」那句时，一个字符都不动")
    void plainTextIsLeftAlone() {
        String own = "问题：为什么这张表的外键没建索引？";
        SessionEvent plain = userEvent(own, Map.of());

        assertThat(JdbcSessionQuery.visibleUserText(plain)).isEqualTo(own);
    }

    /** 知识库那层拼出来的那条，形如骨架：头 + 用法 + 问题 + 回答。 */
    private static String shell(String question) {
        return """
                下面是从内部知识库里检索到的资料，可能相关、也可能不相关。

                ---------------------
                （这一轮没有检索到任何资料。）
                ---------------------

                用法：
                1. 用到资料就标出处。

                问题：%s

                回答：
                """.formatted(question).strip();
    }

    private static SessionEvent userEvent(String text, Map<String, Object> metadata) {
        return SessionEvent.builder()
                .sessionId("claw4j:user:d3:http:http:web-1")
                .message(UserMessage.builder().text(text).metadata(metadata).build())
                .build();
    }

    private static Session session(Map<String, Object> metadata) {
        return Session.builder()
                .id("claw4j:user:d3:http:http:web-1")
                .createdAt(Instant.parse("2026-12-05T10:00:00Z"))
                .metadata(metadata)
                .build();
    }
}
