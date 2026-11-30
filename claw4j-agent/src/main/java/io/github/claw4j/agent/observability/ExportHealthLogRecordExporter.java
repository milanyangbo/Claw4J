package io.github.claw4j.agent.observability;

import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.logs.data.LogRecordData;
import io.opentelemetry.sdk.logs.export.LogRecordExporter;

import java.util.Collection;

/**
 * 给一个 OTLP 事件（logs）出口包一层计数：规则与缘由见 {@link ExportHealth}，
 * 这里只做 LogRecordExporter 的适配。质量分数走的就是这条出口。
 *
 * <p>没有 {@link MeterRegistry} 时整层退化成直通。
 */
final class ExportHealthLogRecordExporter implements LogRecordExporter {

    /** 语义约定里的名字，改它等于让现成的看板与告警模板失效。 */
    static final String EXPORTED = ExportHealth.Signal.LOG_RECORD.metric;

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
        return new ExportHealthLogRecordExporter(delegate,
                ExportHealth.create(meters, ExportHealth.Signal.LOG_RECORD, componentName));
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
