package io.github.claw4j.agent.observability;

import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.logs.data.LogRecordData;
import io.opentelemetry.sdk.logs.export.LogRecordExporter;

import java.util.Collection;

/**
 * 给一个 OTLP 事件（logs）出口外面包一层计数：这一批事件到底送到没有。
 *
 * <p>与 {@link ExportHealthSpanExporter} 是对称的两份，只换语义约定里的名字与单位；
 * 计数规则在 {@link ExportHealth}，这里只做类型适配。
 *
 * <p>需要它是因为同一条理由：{@code BatchLogRecordProcessor} 在队列满或导出失败时只在
 * 自己的日志里说一句，没有任何一个数——事件全丢与「这一小时没事件」在图上长得一样，
 * 而质量分数走的正是这条出口。
 */
final class ExportHealthLogRecordExporter implements LogRecordExporter {

    /** 语义约定里的名字，改它等于让现成的看板与告警模板失效。 */
    static final String EXPORTED = "otel.sdk.exporter.log.exported";

    private final LogRecordExporter delegate;

    private final ExportHealth health;

    private ExportHealthLogRecordExporter(LogRecordExporter delegate, ExportHealth health) {
        this.delegate = delegate;
        this.health = health;
    }

    /**
     * 包一层计数。
     *
     * @param delegate      真正的出口
     * @param meters        指标注册表；为空时返回原出口
     * @param componentName 组件名，形如 {@code otlp_http_log_record_exporter/0}
     * @return 带计数的出口
     */
    static LogRecordExporter wrap(LogRecordExporter delegate, MeterRegistry meters, String componentName) {
        if (meters == null) {
            return delegate;
        }
        return new ExportHealthLogRecordExporter(delegate, ExportHealth.create(meters, EXPORTED, "{log_record}",
                "otlp_http_log_record_exporter", componentName,
                "导出完成的 log record 数：失败时带 error.type，成功时不许带"));
    }

    @Override
    public CompletableResultCode export(Collection<LogRecordData> records) {
        CompletableResultCode result = delegate.export(records);
        health.record(result, records.size());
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
