package io.github.claw4j.agent.observability;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.slf4j.MDC;

/**
 * 把 traceId / spanId 放进日志的 MDC：一条请求打出来的每一行都带得上它。
 *
 * <p>为什么需要单独一层：{@code micrometer-tracing-bridge-otel} 只把 observation 接到 OTel 的
 * span 上，**不碰 MDC**（MDC 是日志侧的事，框架把它留给 {@code ScopeDecorator}，而
 * {@code OtelCurrentTraceContext} 的构造器不接受装饰器）。这一步自己补，代价是一个 handler。
 *
 * <p>为什么不用「onStart 塞、onStop 删」：observation 是嵌套的，子 span 结束时父 span 的
 * traceId 还得在。所以进出都记原值——{@code onStart} 存一份旧的，{@code onStop} 原样放回去。
 * 只删不恢复的写法在深层嵌套里会让根 span 那段日志丢掉 traceId，而这种缺口看起来像「埋点没生效」。
 *
 * <p>注册在官方 handler **之后**：那时当前 span 才存在。{@code onStop} 是逆序，所以 MDC 在
 * span 结束前就恢复好了。
 */
final class TraceIdMdcHandler implements ObservationHandler<Observation.Context> {

    /** 与 {@code logging.pattern.level} 里的占位符同名。 */
    static final String TRACE_ID = "traceId";

    /** 同上。 */
    static final String SPAN_ID = "spanId";

    /** 进入这一段之前的 MDC 值，退出时原样恢复。 */
    private static final String PREVIOUS_KEY = TraceIdMdcHandler.class.getName() + ".previous";

    private final Tracer tracer;

    TraceIdMdcHandler(Tracer tracer) {
        this.tracer = tracer;
    }

    @Override
    public void onStart(Observation.Context context) {
        Span span = tracer.currentSpan();
        if (span == null) {
            return;
        }
        // 两个值都可能本来就没有，用数组而不是 Map：Map.of 装不下 null。
        context.put(PREVIOUS_KEY, new String[]{MDC.get(TRACE_ID), MDC.get(SPAN_ID)});
        put(TRACE_ID, span.context().traceId());
        put(SPAN_ID, span.context().spanId());
    }

    @Override
    public void onStop(Observation.Context context) {
        Object previous = context.get(PREVIOUS_KEY);
        if (!(previous instanceof String[] values)) {
            return;
        }
        put(TRACE_ID, values[0]);
        put(SPAN_ID, values[1]);
    }

    @Override
    public boolean supportsContext(Observation.Context context) {
        return true;
    }

    /**
     * 写回一个值：null 表示这一段之前没有它，那就删掉——留一个空串会让「没有 traceId」
     * 与「traceId 是空」在日志里长得一样。
     *
     * @param key 占位符名
     * @param value 要写的值，可为 null
     */
    private static void put(String key, String value) {
        if (value == null || value.isBlank()) {
            MDC.remove(key);
        }
        else {
            MDC.put(key, value);
        }
    }
}
