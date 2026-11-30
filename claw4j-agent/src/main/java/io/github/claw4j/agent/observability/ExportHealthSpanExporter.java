package io.github.claw4j.agent.observability;

import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SpanExporter;

import java.util.Collection;

/**
 * 给一个 OTLP span 出口外面包一层计数：这一批 span 到底送到没有。
 *
 * <p>为什么需要它：{@code BatchSpanProcessor} 在队列满时只往自己的日志里打一行 WARN，
 * 导出失败也只是一句 "Failed to export spans"——没有任何一个数。后端挂一小时，
 * 看板上是"这段时间没有请求"，而真相是"数据全丢了"，两者在图上长得一样。
 *
 * <p>指标名与标签照 OTel SDK 自监控语义约定（{@code otel.sdk.exporter.span.exported}），
 * 计的是 span 条数而不是批次：一批 512 条失败，丢的是 512 条，记 1 会让"丢了多少"
 * 少一个数量级。规则本身在 {@link ExportHealth}，这里只做类型适配。
 *
 * <p>没有 {@link MeterRegistry} 时（观测没开）整层退化成直通，不加任何开销。
 */
final class ExportHealthSpanExporter implements SpanExporter {

    /** 语义约定里的名字，改它等于让现成的看板与告警模板失效。 */
    static final String EXPORTED = "otel.sdk.exporter.span.exported";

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
        return new ExportHealthSpanExporter(delegate, ExportHealth.create(meters, EXPORTED, "{span}",
                "otlp_http_span_exporter", componentName,
                "导出完成的 span 数：失败时带 error.type，成功时不许带"));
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
