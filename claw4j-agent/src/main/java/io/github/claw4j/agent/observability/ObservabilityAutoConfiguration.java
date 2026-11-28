package io.github.claw4j.agent.observability;

import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.handler.DefaultTracingObservationHandler;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;

import java.util.concurrent.TimeUnit;

/**
 * trace 导出的装配（P14）：默认一件都不装，配了 {@code claw4j.observability.enabled=true} 才进来，
 * 进来之后还要看端点配没配。
 *
 * <p>这一层只剩两件事：建一个走 OTLP 的 provider，和把 Micrometer 的 observation 接到它上面。
 * span 本身由 Spring AI 的 observation 产出——ChatClient、每个 advisor、ChatModel、EmbeddingModel、
 * VectorStore、Tool 各一条，**不再手写埋点**（原先的 {@code SpanTracer} 与
 * {@code execution} / {@code model.turn} / {@code tool.*} 三类 span 已删除）。
 *
 * <p>桥接用 {@code micrometer-tracing-bridge-otel} 的 {@link DefaultTracingObservationHandler}：
 * 它认 Micrometer 的 {@code Tracer}，{@link OtelTracer} 把那个 Tracer 接到 OTel 上。版本是钉死的——
 * bridge 1.5.6 要 otel 1.49，两个都锁在根 pom 里，换一个就得一起换。
 *
 * <p>三个 bean 的边界：
 * <ul>
 *   <li>{@link SdkTracerProvider} 只在配了端点时存在。它是「导不导」唯一可断言的东西。</li>
 *   <li>{@code otelObservationSpans} 在单例建完之后把 handler 追加进 registry——早于它注册会写进
 *       一个随后被替换掉的对象。</li>
 *   <li>{@link FlushOnShutdown} 退出时先 flush 再 close，见它的注释。</li>
 * </ul>
 *
 * <p>关着的时候一个 bean 都不建：关掉是绝大多数部署的默认，而一个空转的 provider 会带起一个 batch
 * 线程与一个连接池——省电开关不该只是少发几条数据。
 */
@AutoConfiguration
@ConditionalOnProperty(value = "claw4j.observability.enabled", havingValue = "true")
@EnableConfigurationProperties(ObservabilityProperties.class)
public class ObservabilityAutoConfiguration {

    /** instrumentation 名。后端里按它区分「是哪套代码产生的 span」。 */
    static final String INSTRUMENTATION = "io.github.claw4j";

    /** resource 上的服务名。常量而不是字面量，是因为它同时出现在配置的默认值里。 */
    private static final AttributeKey<String> SERVICE_NAME = AttributeKey.stringKey("service.name");

    /** 退出时最多等这么久把队列吐完。 */
    private static final int FLUSH_TIMEOUT_SECONDS = 5;

    private static final Logger log = LoggerFactory.getLogger(ObservabilityAutoConfiguration.class);

    /**
     * 真的往外导的那一半。端点为空时这个 bean 不存在。
     *
     * <p>{@code destroyMethod = ""} 是刻意的：生命周期交给 {@link FlushOnShutdown}，由它保证先 flush
     * 再 close。让 Spring 按推断关掉 provider 的话，关闭顺序取决于 bean 的销毁次序，而「没来得及吐完」
     * 的表现是退出前那几条 span 不见了——恰好是出事时最想看的那几条。
     *
     * <p>采样用 {@code ParentBased(TraceIdRatioBased)}：裸的 ratio 在有父 span 的情况下仍可能把子 span
     * 丢掉，表现是 trace 里有 chat_client、没有 advisor，而这种缺口看起来像链路断了。
     *
     * <p>走 HTTP 不走 gRPC：{@code exporter-otlp} 的运行时依赖只带 {@code exporter-sender-okhttp}，
     * gRPC 那一条编译得过、启动时找不到 sender。
     *
     * @param properties 观测配置
     * @return 配好采样、batch 与 exporter 的 provider
     */
    @Bean(destroyMethod = "")
    @Conditional(OtlpConfiguredCondition.class)
    public SdkTracerProvider sdkTracerProvider(ObservabilityProperties properties) {
        OtlpHttpSpanExporter exporter = OtlpHttpSpanExporter.builder()
                .setEndpoint(properties.tracesEndpoint())
                .setTimeout(properties.timeout())
                .build();
        return SdkTracerProvider.builder()
                .setResource(Resource.getDefault().merge(
                        Resource.create(Attributes.of(SERVICE_NAME, properties.serviceName()))))
                .setSampler(Sampler.parentBased(Sampler.traceIdRatioBased(properties.sampleRatio())))
                .addSpanProcessor(BatchSpanProcessor.builder(exporter)
                        .setMaxQueueSize(properties.maxQueueSize())
                        .build())
                .build();
    }

    /**
     * 把 Spring AI 那套 observation 变成 span：ChatClient、每个 advisor、ChatModel、工具各一条。
     *
     * <p>注册点选 {@link SmartInitializingSingleton} 而不是普通 bean：Boot 的
     * {@code ObservationRegistry} 要等 metrics 那一侧装配完才稳定，早于它就注册等于写进一个
     * 随后被替换掉的对象。这个回调在全部单例建好之后执行，那时 registry 已经不会再变。
     *
     * <p>两个 handler 的顺序有意义：官方那个在 {@code onStart} 里建 span 并 makeCurrent，内容 handler
     * 才有「当前 span」可写；{@code onStop} 是逆序，所以内容在 span 结束前落完。
     *
     * @param registries Boot 建的观测注册表
     * @param provider 端点配了才有的 provider
     * @return 单例建完后追加 handler
     */
    @Bean
    @Conditional(OtlpConfiguredCondition.class)
    public SmartInitializingSingleton otelObservationSpans(ObjectProvider<ObservationRegistry> registries,
                                                          SdkTracerProvider provider) {
        return () -> {
            ObservationRegistry registry = registries.getIfAvailable();
            if (registry == null || registry.isNoop()) {
                log.warn("没有可用的 ObservationRegistry：Spring AI 的 observation 不会变成 span");
                return;
            }
            // EventPublisher 给空实现：这一版不发 span 事件，而 null 会被内部直接调用。
            io.micrometer.tracing.Tracer tracer = new OtelTracer(
                    provider.get(INSTRUMENTATION), new OtelCurrentTraceContext(), event -> {
                    });
            registry.observationConfig()
                    .observationHandler(new DefaultTracingObservationHandler(tracer))
                    .observationHandler(new LlmContentObservationHandler(tracer))
                    // 日志侧：把 traceId / spanId 塞进 MDC，一行日志就能拿到去 Jaeger 查的钥匙。
                    .observationHandler(new TraceIdMdcHandler(tracer));
            log.info("Spring AI 的 observation 已接到 OTel（bridge {}）：registry={}",
                    OtelTracer.class.getPackage().getImplementationVersion(),
                    registry.getClass().getSimpleName());
        };
    }

    /**
     * 退出前把 batch 队列吐完，再关 provider。
     *
     * <p>不 flush 的代价是「丢的恰好是出事前那几秒」：batch 默认 5 秒一批，进程退出时手里通常还压着
     * 最后一批，而那一刻的 span 正是有人去翻 trace 的原因。
     *
     * <p>用独立的 bean 而不是 {@code @PreDestroy} 挂在装配类上：销毁顺序由 bean 依赖决定，而这个
     * bean 依赖 provider，于是它一定在 provider 之前被销毁。
     *
     * @param provider 要收尾的 provider
     * @return 退出时的收尾钩子
     */
    @Bean(destroyMethod = "close")
    @Conditional(OtlpConfiguredCondition.class)
    public FlushOnShutdown flushOnShutdown(SdkTracerProvider provider) {
        return new FlushOnShutdown(provider);
    }

    /**
     * 关闭顺序：先 flush（把队列吐给 exporter），再 close。等它有上限，退出路径不能无限等。
     */
    static final class FlushOnShutdown implements AutoCloseable {

        private final SdkTracerProvider provider;

        FlushOnShutdown(SdkTracerProvider provider) {
            this.provider = provider;
        }

        /** 先 flush 再 close，最多等 {@value #FLUSH_TIMEOUT_SECONDS} 秒。 */
        @Override
        public void close() {
            provider.forceFlush().join(FLUSH_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            provider.close();
        }
    }
}
