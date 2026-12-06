package io.github.claw4j.observability;

import io.github.claw4j.domain.port.PromptArchive;
import io.github.claw4j.observability.quality.LangfuseScoreSink;
import io.github.claw4j.observability.quality.OtelEventSink;
import io.github.claw4j.observability.quality.QualityEvaluation;
import io.github.claw4j.observability.quality.QualityScoreSink;
import io.github.claw4j.model.catalog.ModelRole;
import io.github.claw4j.model.routing.ModelRoles;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.handler.DefaultTracingObservationHandler;
import io.micrometer.tracing.otel.bridge.OtelBaggageManager;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.common.Attributes;
import io.opentelemetry.api.common.AttributesBuilder;
import io.opentelemetry.exporter.otlp.http.logs.OtlpHttpLogRecordExporter;
import io.opentelemetry.exporter.otlp.http.trace.OtlpHttpSpanExporter;
import io.opentelemetry.exporter.logging.LoggingSpanExporter;
import io.opentelemetry.instrumentation.reactor.v3_1.ContextPropagationOperator;
import io.opentelemetry.sdk.logs.SdkLoggerProvider;
import io.opentelemetry.sdk.logs.export.BatchLogRecordProcessor;
import io.opentelemetry.sdk.logs.export.LogRecordExporter;
import io.opentelemetry.sdk.resources.Resource;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.SdkTracerProviderBuilder;
import io.opentelemetry.sdk.trace.export.BatchSpanProcessor;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.bridge.SLF4JBridgeHandler;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.BeanFactoryAware;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.task.TaskExecutor;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * trace 导出的装配：默认一件都不装，配了 {@code claw4j.observability.enabled=true} 才进来，进来之后
 * 还要看端点配没配。
 *
 * <p>这一层只有两件事：建一个走 OTLP 的 provider，把 Micrometer 的 observation 接到它上面。span 本身
 * 由 Spring AI 的 observation 产出——ChatClient、每个 advisor、ChatModel、EmbeddingModel、VectorStore、
 * Tool 各一条，不再手写埋点。
 *
 * <p>桥接用 {@code micrometer-tracing-bridge-otel} 的 {@link DefaultTracingObservationHandler}：它认
 * Micrometer 的 {@code Tracer}，{@link OtelTracer} 把那个 Tracer 接到 OTel 上。版本钉死——bridge
 * 1.5.6 要 otel 1.49，两个都锁在根 pom 里，换一个就得一起换。
 *
 * <p>三个 bean 的边界：{@link SdkTracerProvider} 只在至少一个出口配好时存在，它是「导不导」唯一可
 * 断言的东西（控制台那个默认开，所以观测一开就有 span）；{@code observationInstrumentation} 是个
 * {@link BeanPostProcessor}，注册表一被创建就装上 handler——挂更晚会漏掉启动期的 span（MCP 握手在
 * bean 构造里发生），挂更早会写进一个随后被替换的对象；{@link FlushOnShutdown} 退出时先 flush 再
 * close。
 *
 * <p>关着的时候一个 bean 都不建：关掉是绝大多数部署的默认，而一个空转的 provider 会带起一个 batch
 * 线程与一个连接池。
 */
@AutoConfiguration
@ConditionalOnProperty(value = "claw4j.observability.enabled", havingValue = "true")
@EnableConfigurationProperties(ObservabilityProperties.class)
public class ObservabilityAutoConfiguration {

    /** instrumentation 名。后端里按它区分「是哪套代码产生的 span」。 */
    static final String INSTRUMENTATION = "io.github.claw4j";

    /** resource 上的服务名。常量而不是字面量，是因为它同时出现在配置的默认值里。 */
    private static final AttributeKey<String> SERVICE_NAME = AttributeKey.stringKey("service.name");

    /** 版本。多版本同时在线时，没有它只能靠时间猜哪条 span 来自哪一版。 */
    private static final AttributeKey<String> SERVICE_VERSION = AttributeKey.stringKey("service.version");

    /** 环境（prod / staging / …）。多环境共用一个后端时，没有它分不出 trace 来自哪。 */
    private static final AttributeKey<String> DEPLOYMENT_ENV =
            AttributeKey.stringKey("deployment.environment.name");

    /** 退出时最多等这么久把队列吐完。 */
    private static final int FLUSH_TIMEOUT_SECONDS = 5;

    private static final Logger log = LoggerFactory.getLogger(ObservabilityAutoConfiguration.class);

    /**
     * 真的往外导的那一半。一个出口都没配时这个 bean 不存在。
     *
     * <p>b>两个出口是并列的</b>：{@code endpoint} 配了就往通用 OTLP（Jaeger / Collector）送一份，
     * {@code langfuse} 配齐了就往 Langfuse 再送一份。配哪个用哪个，
     * 都配就都送——各挂一个 {@link BatchSpanProcessor}，两条队列互不相干，
     * 一条的后端挂了另一条照常发。
     */
    @Bean(destroyMethod = "")
    @Conditional(SinkConfiguredCondition.class)
    public SdkTracerProvider sdkTracerProvider(ObservabilityProperties properties,
                                               ObjectProvider<MeterRegistry> meters) {
        MeterRegistry registry = meters.getIfAvailable();
        SdkTracerProviderBuilder builder = SdkTracerProvider.builder()
                .setResource(Resource.getDefault().merge(Resource.create(resourceAttributes(properties))))
                .setSampler(Sampler.parentBased(Sampler.traceIdRatioBased(properties.sampleRatio())))
                // 会话与用户逐 span 携带（票 10）：OTel 的 session 约定要求这对属性出现在该 session 内
                // 产生的**所有** span 上，不只是根。恒挂——它对 Jaeger 同样有用，不随 Langfuse 开关变。
                .addSpanProcessor(new SessionBaggageSpanProcessor());
        if (properties.consoleExporting()) {
            // 控制台出口：同步、不排队，span 一结束就打出来。它走 java.util.logging，
            // 由 julBridge 那个 bean 接到 logback 上——不接的话输出会绕开下面这套前缀格式。
            builder.addSpanProcessor(SimpleSpanProcessor.create(LoggingSpanExporter.create()));
        }
        if (properties.exporting()) {
            builder.addSpanProcessor(batch(properties, OtlpHttpSpanExporter.builder()
                    .setEndpoint(properties.tracesEndpoint())
                    .setTimeout(properties.timeout())
                    .build(), registry, "otlp_http_span_exporter/0"));
        }
        ObservabilityProperties.Langfuse langfuse = properties.langfuse();
        if (langfuse.exporting()) {
            builder.addSpanProcessor(batch(properties, OtlpHttpSpanExporter.builder()
                    .setEndpoint(langfuse.tracesEndpoint())
                    .setTimeout(properties.timeout())
                    // Langfuse 只认 Basic。用它的路径而不复用通用出口，见 Langfuse#tracesEndpoint 的注释。
                    .addHeader("Authorization", langfuse.authorization())
                    // 不带这个头，v4 的数据模型最多延迟十分钟才可见；带了是实时。
                    .addHeader("x-langfuse-ingestion-version", "4")
                    .build(), registry, "otlp_http_span_exporter/1"));
        }
        return builder.build();
    }

    /**
     * 事件的出口。**只有配了 {@code logs-endpoint} 才建**：Jaeger 的 {@code /v1/logs} 是 404、
     * langfuse-lite 是 501、Langfuse 官方只收 traces，默认往那儿发等于每个部署白开一条队列，
     * 而队列满时的丢包日志看起来像「观测出问题了」。
     *
     * <p>{@link #sdkTracerProvider} 用同一个 resource：同一次运行里，
     * `service.name` 在 trace 与事件上必须是同一个值，否则后端按服务名聚合时会把它们算成两个服务。
     */
    @Bean(destroyMethod = "")
    @Conditional(LogsConfiguredCondition.class)
    public SdkLoggerProvider sdkLoggerProvider(ObservabilityProperties properties,
                                               ObjectProvider<MeterRegistry> meters) {
        LogRecordExporter exporter = ExportHealthLogRecordExporter.wrap(
                OtlpHttpLogRecordExporter.builder()
                        .setEndpoint(properties.logsEndpoint())
                        .setTimeout(properties.timeout())
                        .build(),
                meters.getIfAvailable(), "otlp_http_log_record_exporter/0");
        return SdkLoggerProvider.builder()
                .setResource(Resource.getDefault().merge(Resource.create(resourceAttributes(properties))))
                .addLogRecordProcessor(BatchLogRecordProcessor.builder(exporter)
                        .setMaxQueueSize(properties.maxQueueSize())
                        .build())
                .build();
    }

    /**
     * 质量评估。三个协作者都是可选的：判分模型（{@code utility} 角色）、异步执行器、分数去处。
     * 缺哪个就少一个能力，不启动失败——它是可观测性的旁路，不该成为起不来的原因。
     *
     * <p>数去处在这里手工攒而不是靠容器收集：两个出口各有自己的配置条件（Langfuse 要 key 齐、
     * 事件要 logs 地址），写成 {@code List<QualityScoreSink>} 注入就得再写两个 Condition 类，
     * 而这里两行 if 更直白，也不会多出「条件成立但 bean 不存在」的第二种失败方式。
     */
    @Bean
    public QualityEvaluation qualityEvaluation(ObservabilityProperties properties,
                                               ObjectProvider<SdkLoggerProvider> loggerProvider,
                                               @Qualifier("applicationTaskExecutor")
                                               ObjectProvider<TaskExecutor> executor,
                                               ObjectProvider<ModelRoles> roles,
                                               ObjectProvider<MeterRegistry> meters) {
        List<QualityScoreSink> sinks = new ArrayList<>();
        ObservabilityProperties.Langfuse langfuse = properties.langfuse();
        if (langfuse.exporting()) {
            sinks.add(new LangfuseScoreSink(langfuse.endpoint(), langfuse.publicKey(), langfuse.secretKey()));
        }
        SdkLoggerProvider logs = loggerProvider.getIfAvailable();
        if (logs != null) {
            sinks.add(new OtelEventSink(logs));
        }
        ModelRoles byRole = roles.getIfAvailable();
        ChatModel judge = byRole != null && byRole.enabled(ModelRole.utility)
                ? byRole.forRole(ModelRole.utility) : null;
        return new QualityEvaluation(properties.quality(),
                executor.getIfAvailable(), judge, sinks, meters.getIfAvailable());
    }

    /**
     * 一个出口的批量队列。
     *
     * <p>抽出来是因为两条出口除 exporter 外完全一样：队列上限用同一个配置项，超了丢的策略也一致。
     *
     * @param properties    观测配置（取队列上限）
     * @param exporter      这一条出口的 exporter
     * @param meters        指标注册表；为空时不包计数（观测没开就没有可看的地方）
     * @param componentName 这条出口在指标上的名字，两条出口要分得开
     * @return 配好的批量处理器
     */
    private static BatchSpanProcessor batch(ObservabilityProperties properties, OtlpHttpSpanExporter exporter,
                                            MeterRegistry meters, String componentName) {
        return BatchSpanProcessor.builder(ExportHealthSpanExporter.wrap(exporter, meters, componentName))
                .setMaxQueueSize(properties.maxQueueSize())
                .build();
    }

    /**
     * 把 Micrometer 的 observation 接到 OTel 上：ChatClient、每个 advisor、ChatModel、工具各一条。
     *
     * <p>b>为什么是 BeanPostProcessor</b>：注册表（{@code ObservationRegistry}）由 Boot 建，
     * 任何拿它的组件都可能在构造期就用它——MCP 的启动握手就是典型，
     * 那条 {@code mcp connect} 发生在 {@code McpToolProvider} 的构造函数里。
     * 挂在 {@code SmartInitializingSingleton} 上等于等全部单例建完， 那时握手早就跑完了，
     * span 一条都不剩。BPP 在注册表被创建的那一刻进场，之后拿到的都是同一份已装好 handler 的对象——两
     * 头都不漏。
     */
    @Bean
    public static BeanPostProcessor observationInstrumentation() {
        return new Instrumentation();
    }

    /**
     * 注册表一建出来就装上 handler。provider 从 bean 工厂里按需取——它在端点没配时压根不存在。
     */
    static final class Instrumentation implements BeanPostProcessor, BeanFactoryAware {

        private BeanFactory beanFactory;

        @Override
        public void setBeanFactory(BeanFactory beanFactory) {
            this.beanFactory = beanFactory;
        }

        @Override
        public Object postProcessAfterInitialization(Object bean, String beanName) {
            // 判据用「是不是 NOOP 那个单例」，不能用 isNoop()：注册表刚建出来时还没挂任何 handler
            // 与 MeterRegistry，Micrometer 会把它算成 noop（实测 isNoop()=true），而它稍后就被
            // Boot 配上 metrics handler——按 isNoop() 判会在这里整段跳过，且不报错。
            if (bean instanceof ObservationRegistry registry && registry != ObservationRegistry.NOOP) {
                install(registry);
            }
            return bean;
        }

                /** 装上三个 handler。 */
        private void install(ObservationRegistry registry) {
            ObservabilityProperties properties = beanFactory.getBean(ObservabilityProperties.class);
            if (!beanFactory.containsBean("sdkTracerProvider")) {
                // 两种「没建」要说清是哪一种：Langfuse 开着却少了 key，是配置写了一半；
                // 一个都不配，是本来就没打算导。混成一句「没有端点」，前一种会被当成后一种放过去。
                ObservabilityProperties.Langfuse langfuse = properties.langfuse();
                if (langfuse.enabled() && !langfuse.exporting()) {
                    log.warn("Langfuse 出口开着但缺 {}：这一条不会建，span 一条都到不了 Langfuse。"
                            + "补上它，或把 claw4j.observability.langfuse.enabled 关掉", langfuse.missing());
                }
                else {
                    log.warn("观测已开但没有配出口（claw4j.observability.endpoint、langfuse 那一组、"
                            + "以及 console-spans 都被关掉了）：这一轮不会导出任何 span，"
                            + "日志里也不会有 traceId");
                }
                return;
            }
            SdkTracerProvider provider = beanFactory.getBean(SdkTracerProvider.class);
            // EventPublisher 给空实现：这一版不发 span 事件，而 null 会被内部直接调用。
            // 必须给 BaggageManager：三参构造底下是 NOOP，createBaggageInScope 一点效果都没有，
            // 表现是「baggage 写了、子 span 上一条都收不到」且不报错（票 10 踩过）。
            // remoteFields 留空：会话与用户只在本进程内传播，不随出站请求发给 MCP server。
            OtelCurrentTraceContext traceContext = new OtelCurrentTraceContext();
            Tracer tracer = new OtelTracer(
                    provider.get(INSTRUMENTATION), traceContext, event -> {
                    }, new OtelBaggageManager(traceContext, List.of(), List.of()));
            MeterRegistry meters = beanFactory.getBeanProvider(MeterRegistry.class).getIfAvailable();
            registry.observationConfig()
                    .observationHandler(new DefaultTracingObservationHandler(tracer))
                    .observationHandler(new LlmContentObservationHandler(tracer, meters,
                            properties.captureContent(), properties.langfuse().exporting(), properties,
                            // 调用时才取：存档口依赖 JdbcTemplate，现在取会把数据源提前拉起来。
                            () -> beanFactory.getBeanProvider(PromptArchive.class).getIfAvailable()))
                    // 日志侧：把 traceId / spanId 塞进 MDC，一行日志就能拿到去 Jaeger 查的钥匙。
                    .observationHandler(new TraceIdMdcHandler(tracer));
            // 装了几个、往哪儿导要说得出来：这一层出过「silently 没装上」的坑（判空用 isNoop 那次），
            // 一句日志就是以后最快的自检。
            log.info("Spring AI 的 observation 已接到 OTel（bridge {}）：registry={}，handler 3 个，"
                            + "出口 {}（内容捕获 {}，Langfuse 属性映射 {}）",
                    OtelTracer.class.getPackage().getImplementationVersion(),
                    registry.getClass().getSimpleName(),
                    sinks(properties),
                    properties.captureContent() ? "开" : "关",
                    properties.langfuse().exporting() ? "开" : "关");
        }

                /** 这一趟有几个出口、分别是谁。只给数量没用——「配了 Langfuse 却只看到 1 个出口」是配置没生效 最直接的证据。 */
        private static String sinks(ObservabilityProperties properties) {
            StringBuilder sinks = new StringBuilder();
            if (properties.consoleExporting()) {
                sinks.append("控制台");
            }
            if (properties.exporting()) {
                sinks.append(sinks.isEmpty() ? "" : " + ").append("通用 OTLP");
            }
            if (properties.langfuse().exporting()) {
                sinks.append(sinks.isEmpty() ? "" : " + ").append("Langfuse");
            }
            return sinks.toString();
        }
    }

        /** resource 上挂哪几样。 */
    private static Attributes resourceAttributes(ObservabilityProperties properties) {
        AttributesBuilder builder = Attributes.builder()
                .put(SERVICE_NAME, properties.serviceName());
        String version = properties.serviceVersion().isEmpty()
                ? ObservabilityAutoConfiguration.class.getPackage().getImplementationVersion()
                : properties.serviceVersion();
        builder.put(SERVICE_VERSION, version == null || version.isBlank() ? "dev" : version);
        if (!properties.environment().isEmpty()) {
            builder.put(DEPLOYMENT_ENV, properties.environment());
        }
        return builder.build();
    }

    /**
     * reactor 链上的上下文传播（ADR-0044）：用官方的 {@code opentelemetry-reactor-3.1}，
     * 一行 {@code registerOnEachOperator()}，不自己装配 accessor。
     *
     * <p>b>为什么需要它</b>：票 11 只做到「进线程池时设一次当前 span」，
     * 链上再跨一次线程 （{@code publishOn} / {@code subscribeOn} / {@code flatMap}）就断。
     * 官方库接管的是 Reactor 的 {@code onEachOperator}，之后新建的 span 自动挂回发起方那条 trace。
     */
    @Bean(destroyMethod = "close")
    @Conditional(SinkConfiguredCondition.class)
    public ReactorContextPropagation reactorContextPropagation() {
        return new ReactorContextPropagation();
    }

    /**
     * 注册 reactor 的全局上下文传播，容器关闭时注销。
     *
     * <p>官方库是 {@code -alpha} 线（稳定版停在 2021 年的 0.16.1，基线 api 0.16，不可用），
     * 我们只调 {@code create} / {@code registerOnEachOperator} / {@code resetOnEachOperator} 三个方法
     * ——代价与退场条件见 ADR-0044。
     */
    static final class ReactorContextPropagation implements AutoCloseable {

        private final ContextPropagationOperator operator = ContextPropagationOperator.create();

        ReactorContextPropagation() {
            operator.registerOnEachOperator();
            log.info("reactor 上下文传播已开（官方 opentelemetry-reactor-3.1）："
                    + "publishOn / subscribeOn / flatMap 上新建的 span 会挂回父 span");
        }

        /** 注销 hook：不撤的话，同一 JVM 里其他 reactor 链会继续被包一层。 */
        @Override
        public void close() {
            operator.resetOnEachOperator();
        }
    }

    /**
     * 把 {@code java.util.logging} 接到 SLF4J 上。
     *
     * <p>为一件事：官方的 {@link LoggingSpanExporter} 走的是 JUL，不是 SLF4J。不接桥，
     * 它的输出由 JUL 自己的 {@code ConsoleHandler} 打到 stderr，格式是「日期 + 两行 + 信息:」，
     * 既没有本仓库的 {@code [traceId,spanId]} 前缀，也不受 logback 的级别与文件配置管。
     * 接上之后它就和别的日志一样了。
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnBooleanProperty(value = "claw4j.observability.console-spans", matchIfMissing = true)
    public JulBridge julBridge() {
        return new JulBridge();
    }

    /**
     * JUL → SLF4J 的桥，装上与摘掉。
     */
    static final class JulBridge implements AutoCloseable {

        JulBridge() {
            SLF4JBridgeHandler.removeHandlersForRootLogger();
            SLF4JBridgeHandler.install();
            log.info("控制台 span 出口已开：每条 span 结束时打一行（JUL 已接到 SLF4J，"
                    + "前缀与级别跟 logback 走）。关掉用 claw4j.observability.console-spans=false");
        }

        /** 摘掉：同一 JVM 里别的组件不该被我们改道。 */
        @Override
        public void close() {
            SLF4JBridgeHandler.uninstall();
        }
    }

    /**
     * 退出前把 batch 队列吐完，再关 provider。
     *
     * <p>flush 的代价是「丢的恰好是出事前那几秒」：batch 默认 5 秒一批，
     * 进程退出时手里通常还压着最后一批，而那一刻的 span 正是有人去翻 trace 的原因。
     */
    @Bean(destroyMethod = "close")
    @Conditional(SinkConfiguredCondition.class)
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
