package io.github.claw4j.agent.observability;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 一轮对话最终那次模型调用的 trace / span 标识，从写 span 的那一层传给异步评估。
 *
 * <p>为什么要跨层传：分数要挂到**被评估的那条 generation** 上（OTel 语义约定原话
 * "SHOULD be parented to GenAI operation span being evaluated"），而评估发生在回答之后、
 * 在另一个线程上，那时 span 早就结束了。唯一能对回去的是一对字符串。
 *
 * <p>为什么不在业务层取当前 span：流式时业务侧的当前 span 是 {@code claw4j.stream}
 * （票 14 实测过），它的 spanId 不是 generation 的，挂上去就成了「给一个中间层打分」。
 *
 * <p>过期策略与 {@link FirstChunkTimes} 一致：按时间丢，不在请求结束时清——异步任务的起点
 * 可能比请求结束更晚。
 */
public final class GenerationRefs {

    /** 过了这段时间的条目在下次写入时丢掉。 */
    private static final Duration TTL = Duration.ofMinutes(10);

    private static final ConcurrentMap<String, Ref> BY_EXECUTION = new ConcurrentHashMap<>();

    private GenerationRefs() {
    }

    /**
     * 记下这一次执行的 trace 与 generation span。同一次执行多个模型轮次时**后写覆盖**：
     * 用户看到的是最后那一代的答案，评估的对象也是它。
     *
     * @param executionId 这一轮的编号；空则不记
     * @param traceId     链路 id；空则不记（没有 trace 就没有可挂的地方）
     * @param spanId      generation 的 span id；空则不记
     */
    public static void mark(String executionId, String traceId, String spanId) {
        if (executionId == null || executionId.isBlank()
                || traceId == null || traceId.isBlank()
                || spanId == null || spanId.isBlank()) {
            return;
        }
        Instant now = Instant.now();
        Instant expired = now.minus(TTL);
        BY_EXECUTION.entrySet().removeIf(entry -> entry.getValue().at().isBefore(expired));
        BY_EXECUTION.put(executionId, new Ref(traceId, spanId, now));
    }

    /**
     * @param executionId 这一轮的编号
     * @return 这对标识；没有（观测关着、或已过期）时为 null
     */
    public static Ref of(String executionId) {
        return executionId == null ? null : BY_EXECUTION.get(executionId);
    }

    /**
     * @param traceId 链路 id（小写十六进制）
     * @param spanId  generation 的 span id（小写十六进制）
     * @param at      写入时刻，只用于过期
     */
    public record Ref(String traceId, String spanId, Instant at) {
    }
}
