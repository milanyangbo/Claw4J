package io.github.claw4j.agent.observability;

import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;

import java.util.Collection;

/**
 * 给一个 OTLP span 出口包一层计数：规则与缘由见 {@link ExportHealth}，这里只做 SpanExporter 的适配。
 *
 * <p>没有 {@link MeterRegistry} 时（观测没开）整层退化成直通，不加任何开销。
 */
final class ExportHealthSpanExporter implements SpanExporter {

    /** 语义约定里的名字，改它等于让现成的看板与告警模板失效。 */
    static final String EXPORTED = ExportHealth.Signal.SPAN.metric;

    private final SpanExporter delegate;

    private final ExportHealth health;

    private ExportHealthSpanExporter(SpanExporter delegate, ExportHealth health) {
        this.delegate = delegate;
        this.health = health;
    }

    /**
     * 包一层计数。
     *
     * @param delegate      真正的出口
     * @param meters        指标注册表；为空时返回原出口
     * @param componentName 组件名，形如 {@code otlp_http_span_exporter/<n>}——两个出口要分得开
     * @return 带计数的出口
     */
    static SpanExporter wrap(SpanExporter delegate, MeterRegistry meters, String componentName) {
        if (meters == null) {
            return delegate;
        }
        return new ExportHealthSpanExporter(delegate,
                ExportHealth.create(meters, ExportHealth.Signal.SPAN, componentName));
    }

    @Override
    public CompletableResultCode export(Collection<SpanData> spans) {
        CompletableResultCode result = delegate.export(spans);
        health.record(result, spans.size());
        return result;
    }

    @Override
    public CompletableResultCode flush() {
        return delegate.flush();
    }

    @Override
    public CompletableResultCode shutdown() {
        return delegate.shutdown();
    }
}
