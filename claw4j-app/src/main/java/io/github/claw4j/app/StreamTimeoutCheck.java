package io.github.claw4j.app;

import io.github.claw4j.agent.question.AskProperties;
import io.github.claw4j.channel.http.HttpChannelProperties;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 启动期自洽校验：流式连接不能比"一轮里等人回答"的时间还短。
 *
 * <p>为什么这条必须拦：一轮对话最多在一个 HTTP 连接里完成，而这一轮可能停下来等人（
 * {@code claw4j.tools.ask.timeout-seconds}，默认 900 秒）。连接比它短的时候，
 * "人还没答、连接先断"不是概率，是必然——而且断的方式很糟：{@code onTimeout} 会
 * {@code cancel(true)}，模型调用被中断，已经烧掉的 token 与这一轮的结论一起丢掉，
 * 客户端只看到一个 503。原默认是 60 秒而提问默认 900 秒，这个组合从来就不可能成功，
 * 却只在"演示里问了一次人"的时候才暴露。
 *
 * <p>为什么在 app：判据要同时读通道配置（{@code claw4j-channel}）与提问配置
 * （{@code claw4j-agent}），而 channel 不认识 agent（ArchUnit 拦着）。这里两边都依赖，
 * 与 {@link SessionBoundaryCheck} 同一个理由。
 *
 * <p>提问关掉时不判：那种部署里一轮不会停下来等人，连接短一点只是更早断开，不构成"必然失败"。
 */
@Component
class StreamTimeoutCheck implements InitializingBean {

    private final Duration streamTimeout;

    private final boolean askEnabled;

    private final int askTimeoutSeconds;

    StreamTimeoutCheck(ObjectProvider<HttpChannelProperties> http, ObjectProvider<AskProperties> ask) {
        HttpChannelProperties httpProps = http.getIfAvailable();
        this.streamTimeout = httpProps == null ? null : httpProps.getStreamTimeout();
        AskProperties askProps = ask.getIfAvailable();
        this.askEnabled = askProps != null && askProps.isEnabled();
        this.askTimeoutSeconds = askProps == null ? AskProperties.DEFAULT_TIMEOUT_SECONDS
                : askProps.timeoutSeconds();
    }

    /**
     * 判定在 {@link #verify(Duration, boolean, int)} 里；这里只把两半凑到一起。
     *
     * @throws IllegalStateException 流式超时短于提问超时
     */
    @Override
    public void afterPropertiesSet() {
        verify(streamTimeout, askEnabled, askTimeoutSeconds);
    }

    /**
     * 判定本身。抽成静态方法是为了不靠容器也能验——这一支用错方向就是"演示到一半断线"，
     * 而得有一个用例钉住它。
     *
     * @param streamTimeout    {@code claw4j.channel.http.stream-timeout}；null 表示这条通道没开，不判
     * @param askEnabled       提问工具装没装
     * @param askTimeoutSeconds 一次最多等人多久
     * @throws IllegalStateException 连接比等人的时间还短
     */
    static void verify(Duration streamTimeout, boolean askEnabled, int askTimeoutSeconds) {
        if (streamTimeout == null || !askEnabled) {
            return;
        }
        if (streamTimeout.toSeconds() >= askTimeoutSeconds) {
            return;
        }
        throw new IllegalStateException(
                "claw4j.channel.http.stream-timeout 是 " + streamTimeout.toSeconds() + " 秒，"
                        + "比 claw4j.tools.ask.timeout-seconds（" + askTimeoutSeconds + " 秒）还短。"
                        + "这个组合下只要模型问一句人，连接就一定先断，而断开会取消整个模型调用："
                        + "那一轮已经烧掉的 token 与结果一起丢，客户端只看到 503。"
                        + "把 stream-timeout 调到至少 " + askTimeoutSeconds + " 秒（默认 1800），"
                        + "或者把 claw4j.tools.ask.enabled 关掉——关掉之后一轮不会停下来等人。");
    }
}
