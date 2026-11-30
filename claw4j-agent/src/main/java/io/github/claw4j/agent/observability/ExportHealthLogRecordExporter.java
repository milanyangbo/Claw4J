package io.github.claw4j.agent.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.logs.data.LogRecordData;
import io.opentelemetry.sdk.logs.export.LogRecordExporter;

import java.util.Collection;

/**
 * 给一个 OTLP 事件（logs）出口外面包一层计数：这一批事件到底送到没有。
 *
 * <p>与 {@link ExportHealthSpanExporter} 是对称的两份，只换语义约定里的名字与单位。
 * 需要它是因为同一条理由：{@code BatchLogRecordProcessor} 在队列满或导出失败时只在
 * 自己的日志里说一句，**没有任何一个数**——事件全丢与「这一小时没事件」在图上长得一样，
 * 而质量分数走的正是这条出口。
 *
 * <p>指标名与标签照 OTel SDK 自监控语义约定（{@code otel.sdk.exporter.log.exported}）：
 * Counter、单位 {@code {log_record}}、必带 {@code otel.component.type} 与
 * {@code otel.component.name}；失败时加 {@code error.type}，成功时**不许**带。
 * {@code CompletableResultCode} 不带原因，所以按约定「无拒绝原因时用 {@code rejected}」。
 *
 * <p>计的是 **log record 条数**，不是批次：一批 512 条失败，丢的是 512 条。
 *
 * <p>没有 {@link MeterRegistry} 时整层退化成直通，不加任何开销。
 */
final class ExportHealthLogRecordExporter implements LogRecordExporter {

    /** 语义约定里的名字，改它等于让现成的看板与告警模板失效。 */
    static final String EXPORTED = "otel.sdk.exporter.log.exported";

    private final LogRecordExporter delegate;

    private final Counter succeeded;

    private final Counter rejected;

    private ExportHealthLogRecordExporter(LogRecordExporter delegate, Counter succeeded, Counter rejected) {
        this.delegate = delegate;
        this.succeeded = succeeded;
        this.rejected = rejected;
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
                counter(meters, componentName, null),
                counter(meters, componentName, "rejected"));
    }

    @Override
    public CompletableResultCode export(Collection<LogRecordData> records) {
        int count = records.size();
        CompletableResultCode result = delegate.export(records);
        // 只在最终结果上计一次：重试由 exporter 内部完成，中间失败不该被记成丢数据。
        result.whenComplete(() -> {
            if (result.isSuccess()) {
                succeeded.increment(count);
            }
            else {
                rejected.increment(count);
            }
        });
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

    private static Counter counter(MeterRegistry meters, String componentName, String errorType) {
        Counter.Builder builder = Counter.builder(EXPORTED)
                .description("导出完成的 log record 数：失败时带 error.type，成功时不许带")
                .baseUnit("{log_record}")
                .tag("otel.component.type", "otlp_http_log_record_exporter")
                .tag("otel.component.name", componentName);
        if (errorType != null) {
            builder.tag("error.type", errorType);
        }
        return builder.register(meters);
    }
}
