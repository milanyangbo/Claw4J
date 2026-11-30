package io.github.claw4j.agent.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.sdk.common.CompletableResultCode;

/**
 * 一个 OTLP 出口的两个计数器：送到的、被拒的。
 *
 * <p>span 与 log record 两个出口的计数规则一个字都不差——名字与单位照 OTel SDK 自监控语义约定
 * （{@code otel.sdk.exporter.<signal>.exported}，Counter，失败时带 {@code error.type} 而成功时
 * 不许带），按<b>条数</b>计而不是批次，重试由 exporter 内部完成所以只在最终结果上计一次。
 * 差的是名字里的 signal、单位与 {@code otel.component.type}，全由调用方给。
 *
 * <p>没有 {@link MeterRegistry} 时不存在这个对象（{@code create} 返回 null 的替代是调用方先判），
 * 两个装饰器那时都退化成直通。
 */
final class ExportHealth {

    private final Counter succeeded;

    private final Counter rejected;

    private ExportHealth(Counter succeeded, Counter rejected) {
        this.succeeded = succeeded;
        this.rejected = rejected;
    }

    /**
     * 建一对计数器。
     *
     * @param meters        指标注册表，不可为 null
     * @param metric        语义约定里的指标名，如 {@code otel.sdk.exporter.span.exported}
     * @param unit          单位，如 {@code {span}} / {@code {log_record}}
     * @param componentType {@code otel.component.type} 的值，如 {@code otlp_http_span_exporter}
     * @param componentName {@code otel.component.name} 的值，两个出口要分得开
     * @param description   人读的说明
     * @return 一对计数器
     */
    static ExportHealth create(MeterRegistry meters, String metric, String unit, String componentType,
                               String componentName, String description) {
        return new ExportHealth(
                counter(meters, metric, unit, componentType, componentName, description, null),
                counter(meters, metric, unit, componentType, componentName, description, "rejected"));
    }

    /**
     * 按条数记一次最终结果。成功不加 {@code error.type}，失败加 {@code rejected}——
     * {@link CompletableResultCode} 不带原因，按约定「无拒绝原因时用 rejected」。
     *
     * @param result 出口返回的结果
     * @param count  这一批的条数
     */
    void record(CompletableResultCode result, int count) {
        result.whenComplete(() -> {
            if (result.isSuccess()) {
                succeeded.increment(count);
            }
            else {
                rejected.increment(count);
            }
        });
    }

    private static Counter counter(MeterRegistry meters, String metric, String unit, String componentType,
                                   String componentName, String description, String errorType) {
        Counter.Builder builder = Counter.builder(metric)
                .description(description)
                .baseUnit(unit)
                .tag("otel.component.type", componentType)
                .tag("otel.component.name", componentName);
        if (errorType != null) {
            builder.tag("error.type", errorType);
        }
        return builder.register(meters);
    }
}
