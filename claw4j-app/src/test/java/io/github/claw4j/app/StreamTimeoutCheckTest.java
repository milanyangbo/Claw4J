package io.github.claw4j.app;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 流式连接不能比"等人回答"的时间还短。
 *
 * <p>这条判据的反面代价是实测撞出来的：默认 {@code stream-timeout} 曾是 60 秒、提问超时 900 秒，
 * 演示里问了一句人，连接先断，{@code onTimeout} 把模型调用 {@code cancel(true)} 掉——
 * 7160 个 token 白烧，库里一条审计都没有，客户端只看到 503。所以这里盯的是"必然失败"的组合，
 * 不是"配置不好看"。
 */
class StreamTimeoutCheckTest {

    @Test
    @DisplayName("连接比提问超时短 → 抛，消息里两个键都点得到")
    void refusesWhenStreamIsShorterThanAsk() {
        assertThatThrownBy(() -> StreamTimeoutCheck.verify(Duration.ofSeconds(60), true, 900))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("claw4j.channel.http.stream-timeout")
                .hasMessageContaining("claw4j.tools.ask.timeout-seconds")
                .hasMessageContaining("900");
    }

    @Test
    @DisplayName("恰好相等 → 不抛（边界取包含：等人到点，连接也到点）")
    void allowsWhenEqual() {
        assertThatCode(() -> StreamTimeoutCheck.verify(Duration.ofSeconds(900), true, 900))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("默认的 1800 对默认的 900 → 不抛")
    void allowsTheDefaults() {
        assertThatCode(() -> StreamTimeoutCheck.verify(Duration.ofSeconds(1800), true, 900))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("提问关掉 → 不判：一轮不会停下来等人，断开只是更早结束")
    void skipsWhenAskIsDisabled() {
        assertThatCode(() -> StreamTimeoutCheck.verify(Duration.ofSeconds(60), false, 900))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("HTTP 通道没开 → 不判（拿不到配置不等于配错了）")
    void skipsWhenChannelIsAbsent() {
        assertThatCode(() -> StreamTimeoutCheck.verify(null, true, 900))
                .doesNotThrowAnyException();
    }
}
