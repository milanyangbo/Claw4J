package io.github.claw4j.agent.observability;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.opentelemetry.sdk.common.CompletableResultCode;

/**
 * 一个 OTLP 出口的两个计数器：送到的、被拒的。
 *
 * <p>为什么需要它：{@code Batch*Processor} 在队列满或导出失败时只往自己的日志里说一句，
 * 没有任何一个数——后端挂一小时，看板上是「这段时间没有请求」，真相是「数据全丢了」。
 *
 * <p>规则照 OTel semconv 的 SDK 自监控条目（{@code otel.sdk.exporter.*}，
 * semantic-conventions 的 {@code otel/sdk} 一节）：按条数计而不是批次（一批 512 条失败，丢的是
 * 512 条），重试由 exporter 内部完成所以只在最终结果上计一次，失败带 {@code error.type=rejected}
 * 而成功不许带。每条 signal 的名字与单位见 {@link Signal}。
 */
final class ExportHealth {

    /**
     * 一条自监控指标的固定四件套：名字、单位、组件类型、说明。改名只改这里。
     */
    enum Signal {

        SPAN("otel.sdk.exporter.span.exported", "{span}", "otlp_http_span_exporter",
                "导出完成的 span 数：失败时带 error.type，成功时不许带"),

        LOG_RECORD("otel.sdk.exporter.log.exported", "{log_record}", "otlp_http_log_record_exporter",
                "导出完成的 log record 数：失败时带 error.type，成功时不许带");

        /** 指标名。装饰器用它对外暴露 {@code EXPORTED} 常量，测试与看板都按它找。 */
        final String metric;

        private final String unit;

        private final String componentType;

        private final String description;

        Signal(String metric, String unit, String componentType, String description) {
            this.metric = metric;
            this.unit = unit;
            this.componentType = componentType;
            this.description = description;
        }
    }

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
     * @param signal        哪条 signal 的自监控条目
     * @param componentName {@code otel.component.name} 的值，两个出口要分得开
     * @return 一对计数器
     */
    static ExportHealth create(MeterRegistry meters, Signal signal, String componentName) {
        return new ExportHealth(
                counter(meters, signal, componentName, null),
                counter(meters, signal, componentName, "rejected"));
    }

    /**
     * 按条数记一次最终结果。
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

    private static Counter counter(MeterRegistry meters, Signal signal, String componentName, String errorType) {
        Counter.Builder builder = Counter.builder(signal.metric)
                .description(signal.description)
                .baseUnit(signal.unit)
                .tag("otel.component.type", signal.componentType)
                .tag("otel.component.name", componentName);
        if (errorType != null) {
            builder.tag("error.type", errorType);
        }
        return builder.register(meters);
    }
}
