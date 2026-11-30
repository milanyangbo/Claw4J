package io.github.claw4j.agent.observability;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 一次执行的「首块到达时刻」，从看得见流的那一层传给写 generation 的那一层。
 *
 * <p>为什么需要一个跨层的桶：Langfuse 的 {@code completion_start_time} 要写在 generation
 * （ChatModel 那条 span）上，而首块只有 {@code ChatClientAgentPort} 看得见，两边唯一的公共标识是
 * executionId。Reactor 的 Context 走不通——{@code contextWrite} 只对**上游**可见（实测：
 * 上游看到 {@code {k,k2}}，下游只看到自己的 {@code {k2}}），而业务侧在 ChatModel 的下游，
 * 读到的永远是 chat_client 那条 observation。
 *
 * <p><b>不能在请求结束时清</b>：实测流式下 ChatClient 的 onStop 早于 ChatModel 的 onStop，
 * 一停就清会让正要写的那一次读到 null（第一版就是这么栽的）。改成按时间过期——写入时顺手丢掉
 * 十分钟前的条目，窗口内最多几十条，内存不会涨。
 */
public final class FirstChunkTimes {

    /** 过了这段时间的条目在下次写入时丢掉。比请求结束更晚，所以不会抢在读取之前。 */
    private static final Duration TTL = Duration.ofMinutes(10);

    private static final ConcurrentMap<String, Instant> BY_EXECUTION = new ConcurrentHashMap<>();

    private FirstChunkTimes() {
    }

    /**
     * 记下首个分块到达的时刻。同一次执行只记第一次，后续分块不覆盖。
     *
     * @param executionId 这一轮的编号；空则不记
     */
    public static void mark(String executionId) {
        if (executionId == null || executionId.isBlank()) {
            return;
        }
        Instant now = Instant.now();
        Instant expired = now.minus(TTL);
        BY_EXECUTION.entrySet().removeIf(entry -> entry.getValue().isBefore(expired));
        BY_EXECUTION.putIfAbsent(executionId, now);
    }

    /**
     * @param executionId 这一轮的编号
     * @return 首块时刻；没收到任何分块时为 null
     */
    public static Instant of(String executionId) {
        return executionId == null ? null : BY_EXECUTION.get(executionId);
    }
}
