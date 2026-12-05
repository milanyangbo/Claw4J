package io.github.claw4j.channel.http;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 会话 id → 请求头取值。
 *
 * <p>这一条的价值全在"还原得准不准"：还原错了不会报错，只会把话发到一个新键上，
 * 聊出一段谁也不认识的新会话——页面看起来一切正常。
 */
class SessionChatRefsTest {

    @Test
    @DisplayName("per-channel-peer 下能还原出请求头要传的值")
    void readsTheChatIdFromAPerChannelPeerSession() {
        assertThat(SessionChatRefs.chatIdOf("claw4j:user:d3:http:http:see2", "d3"))
                .as("chatRef 是 http:<值>，还原时去掉那一层，否则发出去会变成另一个会话")
                .isEqualTo("see2");
    }

    @Test
    @DisplayName("dm-scope: main 的会话没有可续聊的地址")
    void mainScopedSessionHasNoAddress() {
        assertThat(SessionChatRefs.chatIdOf("claw4j:user:d3:main", "d3"))
                .as("main 是「一个人的所有私聊算同一段」占的段，把 main 当 chatId 发出去就聊出新的了")
                .isNull();
    }

    @Test
    @DisplayName("别的通道的会话不给 HTTP 地址")
    void otherChannelsHaveNoHttpAddress() {
        assertThat(SessionChatRefs.chatIdOf("claw4j:user:d3:feishu:feishu:chat-1", "d3")).isNull();
        assertThat(SessionChatRefs.chatIdOf("claw4j:user:d3:cron:daily-report", "d3")).isNull();
    }

    @Test
    @DisplayName("owner 里带冒号也剥得对")
    void ownerWithColonsIsStrippedCorrectly() {
        assertThat(SessionChatRefs.chatIdOf("claw4j:user:team:ops:http:http:web-1", "team:ops"))
                .as("按冒号切会把 team 当成 channel，这条是「用 owner 剥前缀」的回归")
                .isEqualTo("web-1");
    }

    @Test
    @DisplayName("不认识的形状一律 null：宁可只读，不发到猜出来的地方")
    void unknownShapesAreNull() {
        assertThat(SessionChatRefs.chatIdOf(null, "d3")).isNull();
        assertThat(SessionChatRefs.chatIdOf("claw4j:user:d3:http:http:see2", null)).isNull();
        assertThat(SessionChatRefs.chatIdOf("claw4j:user:d3:http:http:see2", "")).isNull();
        assertThat(SessionChatRefs.chatIdOf("another:namespace:d3:http:http:see2", "d3")).isNull();
        assertThat(SessionChatRefs.chatIdOf("claw4j:user:d3:http:http:", "d3")).isNull();
        assertThat(SessionChatRefs.chatIdOf("claw4j:user:d3:http:weird-ref", "d3"))
                .as("chatRef 不从 http: 起就不是本通道写的，别猜")
                .isNull();
    }
}
