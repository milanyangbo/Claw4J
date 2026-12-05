package io.github.claw4j.observability;

import io.github.claw4j.domain.ContextKeys;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.handler.DefaultTracingObservationHandler;
import io.micrometer.tracing.otel.bridge.OtelBaggageManager;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.logs.Logger;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.logs.SdkLoggerProvider;
import io.opentelemetry.sdk.logs.data.LogRecordData;
import io.opentelemetry.sdk.logs.export.LogRecordExporter;
import io.opentelemetry.sdk.logs.export.SimpleLogRecordProcessor;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.observation.ChatClientObservationContext;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingOptions;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.embedding.EmbeddingResponseMetadata;
import org.springframework.ai.embedding.observation.EmbeddingModelObservationContext;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/**
 * 票 13：LLM 指标的名字、单位、桶是否按 OTel GenAI 语义约定。
 *
 * <p>这一组不测业务行为，只测「名字对不对」——名字错了，现成的看板与告警模板都不认，
 * 而这种错在本地看不出：指标确实在，只是没人会去查那个名字。
 */
class GenAiMetricsTest {

    @Test
    @DisplayName("token 用量走标准 Counter 名与 {token} 单位（票 13）")
    void tokenUsageUsesStandardCounters() {
        Run run = new Run(priced("deepseek-chat", 0.28, 0.42));
        run.execute(10, 5);

        Counter input = run.counter("gen_ai.client.inference.usage.input_tokens");
        Counter output = run.counter("gen_ai.client.inference.usage.output_tokens");
        assertThat(input).as("标准名是 gen_ai.client.inference.usage.*，不是旧的 gen_ai.client.token.usage")
                .isNotNull();
        assertThat(input.count()).isEqualTo(10.0);
        assertThat(output.count()).isEqualTo(5.0);
        assertThat(input.getId().getBaseUnit()).isEqualTo("{token}");
        assertThat(input.getId().getTag("gen_ai.operation.name")).isEqualTo("chat");
        assertThat(input.getId().getTag("gen_ai.provider.name")).isEqualTo("deepseek");
        assertThat(input.getId().getTag("gen_ai.token.modality")).isEqualTo("text");
    }

    @Test
    @DisplayName("缓存命中与写入也走标准 Counter，且不把命中从输入里减掉（票 20）")
    void cacheTokensUseStandardCounters() {
        Run run = new Run(priced("deepseek-chat", 0.28, 0.42));
        // 100 输入里有 80 是从供应商缓存来的；这一轮没有写入缓存。
        run.executeWithCache(100, 20, 80L, null);

        Counter cacheRead = run.counter("gen_ai.client.inference.usage.cache_read.input_tokens");
        assertThat(cacheRead).as("标准名：cache_read 是 input 的一个子集，单独发一份")
                .isNotNull();
        assertThat(cacheRead.count()).isEqualTo(80.0);
        assertThat(cacheRead.getId().getBaseUnit()).isEqualTo("{token}");
        assertThat(run.counter("gen_ai.client.inference.usage.input_tokens").count())
                .as("标准写明 input_tokens 'including cached tokens'，所以不减去命中的 80")
                .isEqualTo(100.0);

        assertThat(run.counter("gen_ai.client.inference.usage.cache_write.input_tokens"))
                .as("没有写入就不发这条：0 会被读成「真的没写」，与「没拿到」混成一个数")
                .isNull();
    }

    @Test
    @DisplayName("推理时长进标准 histogram，单位秒（票 13）")
    void inferenceDurationUsesStandardName() {
        Run run = new Run(priced("deepseek-chat", 0.28, 0.42));
        run.execute(10, 5);

        DistributionSummary duration = run.summary("gen_ai.client.inference.duration");
        assertThat(duration).as("标准名是 gen_ai.client.inference.duration；"
                + "Spring AI 自己发的 gen_ai.client.operation 不是标准名").isNotNull();
        assertThat(duration.count()).isEqualTo(1);
        assertThat(duration.getId().getBaseUnit()).as("标准要 UCUM 的 s，不是 seconds")
                .isEqualTo("s");
    }

    @Test
    @DisplayName("配了价格就写 gen_ai.usage.cost，金额 = 输入×单价 + 输出×单价（票 13）")
    void costComesFromConfiguredPricing() {
        Run run = new Run(priced("deepseek-chat", 0.28, 0.42));
        run.execute(10, 5);

        // (10 × 0.28 + 5 × 0.42) / 1_000_000
        assertThat(run.spanAttribute("gen_ai.usage.cost"))
                .as("单价按 $/1M tokens 配，算出来是 USD")
                .isEqualTo((10 * 0.28 + 5 * 0.42) / 1_000_000.0);
    }

    @Test
    @DisplayName("缓存命中那部分按命中价算（票 21）")
    void costCountsCacheHitsAtCachePrice() {
        Run run = new Run(pricedWithCache("deepseek-chat", 0.30, 1.20, 0.006));
        // 100 输入里 80 是供应商缓存来的，20 输出。
        run.executeWithCache(100, 20, 80L, null);

        // (20 × 0.30 + 80 × 0.006 + 20 × 1.20) / 1M；不分档会算成 (100 × 0.30 + 20 × 1.20)
        assertThat(run.spanAttribute("gen_ai.usage.cost"))
                .as("命中价是未命中的 1/50，混着算会把输入成本高估四倍多")
                .isEqualTo(((100 - 80) * 0.30 + 80 * 0.006 + 20 * 1.20) / 1_000_000.0);
    }

    @Test
    @DisplayName("成本按请求完成时刻查时段费率：高峰标价、错峰半价、边界左闭右开（票 22）")
    void costFollowsTimeWindowRate() {
        ObservabilityProperties props = properties("deepseek-chat", 0.30, 1.20, 0.006, List.of(offPeak()));

        assertThat(props.costOf("deepseek-chat", 100, 0, 20, Instant.parse("2026-11-30T02:00:00Z")))
                .as("周一 02:00 UTC 在高峰窗口内，按标价")
                .hasValueCloseTo((100 * 0.30 + 20 * 1.20) / 1_000_000.0, within(1e-12));
        assertThat(props.costOf("deepseek-chat", 100, 80, 20, Instant.parse("2026-11-30T00:30:00Z")))
                .as("周一 00:30 错峰：命中档与其余两档一起减半，不是只打一档")
                .hasValueCloseTo(((100 - 80) * 0.30 + 80 * 0.006 + 20 * 1.20) * 0.5 / 1_000_000.0,
                        within(1e-12));
        assertThat(props.costOf("deepseek-chat", 100, 0, 0, Instant.parse("2026-11-30T01:00:00Z")))
                .as("01:00 整是高峰的起点：区间左闭右开")
                .hasValueCloseTo(100 * 0.30 / 1_000_000.0, within(1e-12));
        assertThat(props.costOf("deepseek-chat", 100, 0, 0, Instant.parse("2026-12-05T02:00:00Z")))
                .as("周六同一钟点不在工作日窗口里，整天错峰")
                .hasValueCloseTo(100 * 0.30 * 0.5 / 1_000_000.0, within(1e-12));
    }

    @Test
    @DisplayName("窗口终点早于起点在构造期就被拒：跨午夜要拆两段（票 22）")
    void rejectsWindowEndingBeforeItStarts() {
        assertThatThrownBy(() -> new ObservabilityProperties.PricingWindow.UtcRange(
                List.of(DayOfWeek.MONDAY), LocalTime.of(22, 0), LocalTime.of(2, 0)))
                .as("写成一段必然是笔误：隐式推断跨午夜，边界一定有人算错")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("跨午夜");
    }

    @Test
    @DisplayName("没配命中价就按输入价；命中数超过输入数不出负数（票 21）")
    void costFallsBackToInputPriceAndClampsCacheHits() {
        Run noCachePrice = new Run(priced("deepseek-chat", 0.30, 1.20));
        noCachePrice.executeWithCache(100, 20, 80L, null);
        assertThat(noCachePrice.spanAttribute("gen_ai.usage.cost"))
                .as("没配第三档时与今天完全一样：不引「部分不知道」这种中间态")
                .isEqualTo((100 * 0.30 + 20 * 1.20) / 1_000_000.0);

        Run bogus = new Run(pricedWithCache("deepseek-chat", 0.30, 1.20, 0.006));
        bogus.executeWithCache(100, 20, 500L, null);
        assertThat(bogus.spanAttribute("gen_ai.usage.cost"))
                .as("厂商报来 500 > 输入 100 时夹到 100，不能靠负数把成本冲掉")
                .isEqualTo((0 * 0.30 + 100 * 0.006 + 20 * 1.20) / 1_000_000.0);
    }

    @Test
    @DisplayName("未配价格就不写 cost：不编 0，也不按别的模型估（票 13）")
    void noPricingMeansNoCost() {
        Run run = new Run(ObservabilityProperties.defaults());
        run.execute(10, 5);

        assertThat(run.spanAttribute("gen_ai.usage.cost"))
                .as("没有价格就空着；写 0 会被读成「这一轮免费」")
                .isNull();
    }

    @Test
    @DisplayName("成本同时进 Counter：金额与 span 属性是同一个数（ADR-0071）")
    void costIsAlsoACounter() {
        Run run = new Run(priced("deepseek-chat", 0.28, 0.42));
        run.execute(10, 5);

        double expected = (10 * 0.28 + 5 * 0.42) / 1_000_000.0;
        Counter cost = run.counter("gen_ai.usage.cost");
        assertThat(cost).as("只有 span 属性时，采样率一调低、或者只看 Grafana，成本就整片消失").isNotNull();
        assertThat(cost.count()).isCloseTo(expected, within(1e-15));
        assertThat(run.spanAttribute("gen_ai.usage.cost"))
                .as("两个出口必须是同一个数：各算一遍迟早对不上")
                .isCloseTo(cost.count(), within(1e-15));
    }

    @Test
    @DisplayName("成本计数器的单位是 USD，且不按模态拆（ADR-0071）")
    void costCounterIsPlainUsd() {
        Run run = new Run(priced("deepseek-chat", 0.28, 0.42));
        run.execute(10, 5);

        Counter cost = run.counter("gen_ai.usage.cost");
        assertThat(cost.getId().getBaseUnit()).as("写 {USD} 只会得到一串下划线，Micrometer 不认注解单位")
                .isEqualTo("USD");
        assertThat(cost.getId().getTag("gen_ai.token.modality"))
                .as("成本是总额：带 multimodal 标签只会把同一个数分成两行").isNull();
        assertThat(cost.getId().getTag("gen_ai.request.model")).isEqualTo("deepseek-chat");
    }

    @Test
    @DisplayName("未配价格时也不发计数器：不拿 0 冒充「免费」（ADR-0071）")
    void noPricingMeansNoCostCounter() {
        Run run = new Run(ObservabilityProperties.defaults());
        run.execute(10, 5);

        assertThat(run.counter("gen_ai.usage.cost"))
                .as("口径要与 span 属性一致：那边不写，这边也不该冒出一条 0")
                .isNull();
    }

    @Test
    @DisplayName("嵌入 token 走自己的标准名，operation 标签是 embeddings（ADR-0071）")
    void embeddingTokensUseTheirOwnMetric() {
        Run run = new Run(priced("text-embedding-v4", 0.07, 0.0));
        run.executeEmbedding(640);

        DistributionSummary tokens = run.summary("gen_ai.client.embeddings.operation.input_tokens");
        assertThat(tokens).as("标准给嵌入的专属名；复用 inference 那两条会被当成「嵌入也走推理」").isNotNull();
        assertThat(tokens.getId().getBaseUnit()).isEqualTo("{token}");
        assertThat(tokens.totalAmount()).isEqualTo(640.0);
        assertThat(tokens.getId().getTag("gen_ai.operation.name")).isEqualTo("embeddings");
    }

    @Test
    @DisplayName("嵌入时长走 gen_ai.client.embeddings.duration，单位 s（ADR-0071）")
    void embeddingDurationUsesItsOwnName() {
        Run run = new Run(priced("text-embedding-v4", 0.07, 0.0));
        run.executeEmbedding(640);

        DistributionSummary duration = run.summary("gen_ai.client.embeddings.duration");
        assertThat(duration).as("与 chat 的 inference.duration 是两个指标：量级差一个数量级")
                .isNotNull();
        assertThat(duration.count()).isEqualTo(1);
        assertThat(duration.getId().getBaseUnit()).isEqualTo("s");
        assertThat(duration.getId().getTag("gen_ai.operation.name")).isEqualTo("embeddings");
        assertThat(duration.getId().getTag("gen_ai.token.modality"))
                .as("时长不按模态拆：跨模态的百分位不可加").isNull();
    }

    @Test
    @DisplayName("嵌入不发 Counter：标准的 embeddings 只定义了直方图（ADR-0071）")
    void embeddingHasNoUsageCounter() {
        Run run = new Run(priced("text-embedding-v4", 0.07, 0.0));
        run.executeEmbedding(640);

        assertThat(run.countersWithPrefix("gen_ai.client.embeddings."))
                .as("总量靠直方图的 _sum；自己补一个 Counter 再挂标准前缀，会被读成标准里有这么一条")
                .isEmpty();
    }

    @Test
    @DisplayName("首块时刻写到 generation 上，是 ISO 8601（票 14）")
    void completionStartTimeBecomesLangfuseAttribute() {
        Run run = new Run(priced("deepseek-chat", 0.28, 0.42), true);
        run.executeStreaming("exec-1", true);

        assertThat(run.stringSpan("chat deepseek-chat", "langfuse.observation.completion_start_time"))
                .as("Langfuse 用它算 TTFT；这一列空着，流式那一轮就只剩总时长，看不出是等首字还是模型慢")
                .matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?Z");
    }

    @Test
    @DisplayName("没收到任何分块就不写 completion_start_time（票 14）")
    void noFirstChunkMeansNoCompletionStart() {
        Run run = new Run(priced("deepseek-chat", 0.28, 0.42), true);
        run.executeStreaming("exec-2", false);

        assertThat(run.stringSpan("chat deepseek-chat", "langfuse.observation.completion_start_time"))
                .as("写一个编出来的时刻比空着更坏")
                .isNull();
    }

    /** 一份只给一个模型定价的配置。 */
    private static ObservabilityProperties priced(String model, double input, double output) {
        return pricedWithCache(model, input, output, null);
    }

    private static ObservabilityProperties pricedWithCache(String model, double input, double output,
                                                          Double cacheRead) {
        return properties(model, input, output, cacheRead, List.of());
    }

    /**
     * DeepSeek 的错峰：工作日 00:00–01:00 与周末整天（这里只取足以区分的两段）。
     *
     * <p>不带 {@code models}：这一组用例测的是"时段怎么算"，与"窗口绑定哪个模型"分开
     * （后者在 {@code PricingWindowTest}）。
     */
    private static ObservabilityProperties.PricingWindow offPeak() {
        return new ObservabilityProperties.PricingWindow("off-peak", 0.5, List.of(
                new ObservabilityProperties.PricingWindow.UtcRange(
                        List.of(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY,
                                DayOfWeek.THURSDAY, DayOfWeek.FRIDAY),
                        LocalTime.MIDNIGHT, LocalTime.of(1, 0)),
                new ObservabilityProperties.PricingWindow.UtcRange(
                        List.of(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY), LocalTime.MIDNIGHT, null)),
                List.of());
    }

    private static ObservabilityProperties properties(String model, double input, double output,
                                                     Double cacheRead,
                                                     List<ObservabilityProperties.PricingWindow> windows) {
        return new ObservabilityProperties(true, "", "claw4j", 1.0, Duration.ofSeconds(5), 64,
                "", "", true, null, "deepseek",
                Map.of(model, new ObservabilityProperties.ModelPrice(input, output, cacheRead)),
                windows, null, null, false);
    }

    /** 跑一次模型调用，把指标与 span 都收下来。 */
    // ---------------------------------------------------------------- 出口自监控（票 17）
    //
    // 每条出口一个组件名，两条出口（通用 / Langfuse）在指标上要分得开。
    //
    // 上面几条管"名字对不对"，这几条管"数据到底出去没有"：后端挂掉时导出失败只在日志里
    // 留一句，看板上表现为"这段时间没有请求"——和业务真的没量长得一样。

    private static final String COMPONENT = "otlp_http_span_exporter/0";

    private static final String LOG_COMPONENT = "otlp_http_log_record_exporter/0";

    @Test
    @DisplayName("导出成功记 otel.sdk.exporter.span.exported，且不带 error.type")
    void successIsCountedWithoutErrorType() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        SpanExporter wrapped = ExportHealthSpanExporter.wrap(new Fixed(true), meters, COMPONENT);

        wrapped.export(List.of(spanData())).join(1, TimeUnit.SECONDS);

        Counter ok = exported(ExportHealthSpanExporter.EXPORTED, meters, false);
        assertThat(ok.count()).isEqualTo(1.0);
        assertThat(ok.getId().getBaseUnit()).as("单位按约定是 {span}").isEqualTo("{span}");
        assertThat(exported(ExportHealthSpanExporter.EXPORTED, meters, true).count())
                .as("成功时不许带 error.type：那一份必须是 0，否则分不清成功与失败")
                .isZero();
    }

    @Test
    @DisplayName("导出失败记同一个计数器，带 error.type=rejected")
    void failureIsCountedWithErrorType() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        SpanExporter wrapped = ExportHealthSpanExporter.wrap(new Fixed(false), meters, COMPONENT);

        wrapped.export(List.of(spanData())).join(1, TimeUnit.SECONDS);

        assertThat(exported(ExportHealthSpanExporter.EXPORTED, meters, true).count())
                .as("CompletableResultCode 不带原因，按约定用 rejected").isEqualTo(1.0);
        assertThat(exported(ExportHealthSpanExporter.EXPORTED, meters, false).count())
                .as("失败那一批不能再记一次成功").isZero();
    }

    @Test
    @DisplayName("计的是 span 条数不是批次：一批三条就该加三")
    void countsSpansNotBatches() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        SpanExporter wrapped = ExportHealthSpanExporter.wrap(new Fixed(true), meters, COMPONENT);

        wrapped.export(List.of(spanData(), spanData(), spanData())).join(1, TimeUnit.SECONDS);

        assertThat(exported(ExportHealthSpanExporter.EXPORTED, meters, false).count())
                .as("记成 1 的话，「丢了多少条」会少一个数量级").isEqualTo(3.0);
    }

    @Test
    @DisplayName("flush 与 shutdown 透传到底层：漏一个就是退出前丢一批")
    void flushAndShutdownDelegate() {
        Fixed delegate = new Fixed(true);
        SpanExporter wrapped = ExportHealthSpanExporter.wrap(delegate, new SimpleMeterRegistry(), COMPONENT);

        wrapped.flush().join(1, TimeUnit.SECONDS);
        wrapped.shutdown().join(1, TimeUnit.SECONDS);

        assertThat(delegate.flushed).isEqualTo(1);
        assertThat(delegate.shutDown).isEqualTo(1);
    }

    @Test
    @DisplayName("没有注册表时整层退化成直通：观测没开就不该多一层壳")
    void withoutRegistryItIsAPassthrough() {
        Fixed delegate = new Fixed(true);

        assertThat(ExportHealthSpanExporter.wrap(delegate, null, COMPONENT))
                .isSameAs(delegate);
    }

    @Test
    @DisplayName("logs 出口成功也记 exported，且不许带 error.type（票 19）")
    void logExportIsCountedWithoutErrorType() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        LogRecordExporter wrapped = ExportHealthLogRecordExporter.wrap(new FixedLog(true), meters, LOG_COMPONENT);

        wrapped.export(logRecords(2)).join(1, TimeUnit.SECONDS);

        assertThat(exported(ExportHealthLogRecordExporter.EXPORTED, meters, false).count())
                .as("按条数计：一批两条就是 2").isEqualTo(2.0);
        assertThat(exported(ExportHealthLogRecordExporter.EXPORTED, meters, true).count())
                .as("成功那份不许带 error.type，否则看板上会凭空多出一堆失败").isZero();
    }

    @Test
    @DisplayName("logs 出口失败记同一个计数器，带 error.type=rejected")
    void logExportFailureCarriesErrorType() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        LogRecordExporter wrapped = ExportHealthLogRecordExporter.wrap(new FixedLog(false), meters, LOG_COMPONENT);

        wrapped.export(logRecords(1)).join(1, TimeUnit.SECONDS);

        assertThat(exported(ExportHealthLogRecordExporter.EXPORTED, meters, true).count())
                .as("这是「分数没送到」唯一能被发现的信号").isEqualTo(1.0);
        assertThat(exported(ExportHealthLogRecordExporter.EXPORTED, meters, false).count())
                .as("失败那一批不能再记一次成功").isZero();
    }

    @Test
    @DisplayName("计的是 log record 条数不是批次：一批三条就该加三")
    void logExportCountsRecordsNotBatches() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        LogRecordExporter wrapped = ExportHealthLogRecordExporter.wrap(new FixedLog(true), meters, LOG_COMPONENT);

        wrapped.export(logRecords(3)).join(1, TimeUnit.SECONDS);

        assertThat(exported(ExportHealthLogRecordExporter.EXPORTED, meters, false).count())
                .as("记成 1 的话，「丢了多少条分数」会少一个数量级").isEqualTo(3.0);
    }

    @Test
    @DisplayName("logs 出口没有注册表时同样退化成直通")
    void logExportWithoutRegistryIsPassthrough() {
        FixedLog delegate = new FixedLog(true);

        assertThat(ExportHealthLogRecordExporter.wrap(delegate, null, LOG_COMPONENT))
                .isSameAs(delegate);
    }

    /** {@code count} 条真实的 LogRecordData：包装层的入参就是它，用真对象才验得到"条数"。 */
    private static List<LogRecordData> logRecords(int count) {
        List<LogRecordData> collected = new ArrayList<>();
        SdkLoggerProvider provider = SdkLoggerProvider.builder()
                .addLogRecordProcessor(SimpleLogRecordProcessor.create(new LogRecordExporter() {

                    @Override
                    public CompletableResultCode export(Collection<LogRecordData> batch) {
                        collected.addAll(batch);
                        return CompletableResultCode.ofSuccess();
                    }

                    @Override
                    public CompletableResultCode flush() {
                        return CompletableResultCode.ofSuccess();
                    }

                    @Override
                    public CompletableResultCode shutdown() {
                        return CompletableResultCode.ofSuccess();
                    }
                }))
                .build();
        Logger logger = provider.get("export-health-test");
        for (int i = 0; i < count; i++) {
            logger.logRecordBuilder().setBody("probe-" + i).emit();
        }
        provider.close();
        return collected;
    }

    /**
     * 取那一份计数：{@code failed=false} 是成功那份（不带 error.type），否则是失败那份。
     *
     * <p>按 tag 有没有 error.type 分，而不是拿 {@code registry.get(...).counter()}——
     * 后者在有多个同 id 前缀的 meter 时会取到"第一个"，恰好是失败那份。
     */
    private static Counter exported(String metric, SimpleMeterRegistry meters, boolean failed) {
        return meters.find(metric).counters().stream()
                .filter(counter -> (counter.getId().getTag("error.type") != null) == failed)
                .findFirst()
                .orElse(null);
    }

    /** 一条真实的 SpanData：包装层的入参就是它，用真对象才验得到"条数"。 */
    private static SpanData spanData() {
        List<SpanData> collected = new ArrayList<>();
        SdkTracerProvider provider = SdkTracerProvider.builder()
                .setSampler(Sampler.alwaysOn())
                .addSpanProcessor(SimpleSpanProcessor.create(new SpanExporter() {

                    @Override
                    public CompletableResultCode export(Collection<SpanData> batch) {
                        collected.addAll(batch);
                        return CompletableResultCode.ofSuccess();
                    }

                    @Override
                    public CompletableResultCode flush() {
                        return CompletableResultCode.ofSuccess();
                    }

                    @Override
                    public CompletableResultCode shutdown() {
                        return CompletableResultCode.ofSuccess();
                    }
                }))
                .build();
        provider.get("export-health-test").spanBuilder("turn").startSpan().end();
        provider.close();
        return collected.getFirst();
    }

    /** 结果由构造时决定、并记下 flush / shutdown 被调了几次。 */
    private static final class Fixed implements SpanExporter {

        private final boolean succeeds;

        private int flushed;

        private int shutDown;

        private Fixed(boolean succeeds) {
            this.succeeds = succeeds;
        }

        @Override
        public CompletableResultCode export(Collection<SpanData> spans) {
            return succeeds ? CompletableResultCode.ofSuccess() : CompletableResultCode.ofFailure();
        }

        @Override
        public CompletableResultCode flush() {
            flushed++;
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode shutdown() {
            shutDown++;
            return CompletableResultCode.ofSuccess();
        }
    }

    /** logs 出口的替身：结果由构造时决定、并记下 flush / shutdown 被调了几次。 */
    private static final class FixedLog implements LogRecordExporter {

        private final boolean succeeds;

        private int flushed;

        private int shutDown;

        private FixedLog(boolean succeeds) {
            this.succeeds = succeeds;
        }

        @Override
        public CompletableResultCode export(Collection<LogRecordData> records) {
            return succeeds ? CompletableResultCode.ofSuccess() : CompletableResultCode.ofFailure();
        }

        @Override
        public CompletableResultCode flush() {
            flushed++;
            return CompletableResultCode.ofSuccess();
        }

        @Override
        public CompletableResultCode shutdown() {
            shutDown++;
            return CompletableResultCode.ofSuccess();
        }
    }

    private static final class Run {

        private final List<SpanData> spans = new CopyOnWriteArrayList<>();

        private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

        private final ObservationRegistry registry = ObservationRegistry.create();

        private final SdkTracerProvider provider;

    Run(ObservabilityProperties properties) {
        this(properties, false);
    }

    Run(ObservabilityProperties properties, boolean langfuse) {
        this.provider = SdkTracerProvider.builder()
                .addSpanProcessor(SimpleSpanProcessor.create(new SpanExporter() {

                    @Override
                    public CompletableResultCode export(Collection<SpanData> batch) {
                        spans.addAll(batch);
                        return CompletableResultCode.ofSuccess();
                    }

                    @Override
                    public CompletableResultCode flush() {
                        return CompletableResultCode.ofSuccess();
                    }

                    @Override
                    public CompletableResultCode shutdown() {
                        return CompletableResultCode.ofSuccess();
                    }
                }))
                .build();
        OtelCurrentTraceContext traceContext = new OtelCurrentTraceContext();
        io.micrometer.tracing.Tracer tracer = new OtelTracer(provider.get("io.github.claw4j"),
                traceContext, event -> {
                }, new OtelBaggageManager(traceContext, List.of(), List.of()));
        registry.observationConfig()
                .observationHandler(new DefaultTracingObservationHandler(tracer))
                .observationHandler(new LlmContentObservationHandler(tracer, meters, true, langfuse, properties,
                        () -> null));
    }

        void execute(int inputTokens, int completionTokens) {
            executeWithCache(inputTokens, completionTokens, null, null);
        }

        void executeWithCache(int inputTokens, int completionTokens, Long cacheRead, Long cacheWrite) {
            Prompt prompt = new Prompt(List.of(new UserMessage("上周成交额多少")));
            ChatModelObservationContext model = ChatModelObservationContext.builder()
                    .prompt(prompt)
                    .provider("deepseek")
                    .build();
            model.setResponse(response(inputTokens, completionTokens, cacheRead, cacheWrite));

            Observation observation = Observation.createNotStarted("chat deepseek-chat",
                    (Supplier<ChatModelObservationContext>) () -> model, registry);
            observation.start();
            try (Observation.Scope ignored = observation.openScope()) {
                // 内容不需要，只要 onStop 那一半
            }
            finally {
                observation.stop();
            }
            provider.forceFlush().join(5, TimeUnit.SECONDS);
        }

        /**
         * 跑一轮**流式**：chat_client 包着 generation，首块时刻由 executionId 接力。
         *
         * <p>结构照生产：ChatModel 的 {@code onStart} 要在 chat_client 的 scope 里，handler 才能用
         * 父 span 把 executionId 接过去。少了这层嵌套，这条用例测不到桥接。
         *
         * @param executionId    这一轮的编号
         * @param withFirstChunk 是否模拟「收到了首块」
         */
        void executeStreaming(String executionId, boolean withFirstChunk) {
            Prompt prompt = new Prompt(List.of(new UserMessage("上周成交额多少")));
            ChatClientRequest request = new ChatClientRequest(prompt,
                    Map.of(ContextKeys.EXECUTION_ID, executionId));
            ChatClientObservationContext client = ChatClientObservationContext.builder()
                    .request(request)
                    .advisors(List.of())
                    .build();
            ChatModelObservationContext model = ChatModelObservationContext.builder()
                    .prompt(prompt)
                    .provider("deepseek")
                    .streaming(true)
                    .build();

            Observation root = Observation.createNotStarted("http.server.requests", registry);
            root.start();
            try (Observation.Scope ignored = root.openScope()) {
                Observation call = Observation.createNotStarted("chat_client",
                        (Supplier<ChatClientObservationContext>) () -> client, registry);
                call.start();
                try (Observation.Scope clientScope = call.openScope()) {
                    Observation turn = Observation.createNotStarted("chat deepseek-chat",
                            (Supplier<ChatModelObservationContext>) () -> model, registry);
                    turn.start();
                    try (Observation.Scope turnScope = turn.openScope()) {
                        if (withFirstChunk) {
                            // 生产里这一句在 ChatClientAgentPort 的 doOnNext 首块回调里。
                            FirstChunkTimes.mark(executionId);
                        }
                        model.setResponse(response(10, 5));
                    }
                    finally {
                        turn.stop();
                    }
                    client.setResponse(new ChatClientResponse(response(10, 5), Map.of()));
                }
                finally {
                    call.stop();
                }
            }
            finally {
                root.stop();
            }
            provider.forceFlush().join(5, TimeUnit.SECONDS);
        }

        /** 一次带 usage 的模型返回。 */
        private static ChatResponse response(int inputTokens, int completionTokens) {
            return response(inputTokens, completionTokens, null, null);
        }

        private static ChatResponse response(int inputTokens, int completionTokens,
                                             Long cacheRead, Long cacheWrite) {
            return ChatResponse.builder()
                    .generations(List.of(new Generation(new AssistantMessage("答"))))
                    .metadata(org.springframework.ai.chat.metadata.ChatResponseMetadata.builder()
                            .model("deepseek-chat")
                            .usage(new DefaultUsage(inputTokens, completionTokens, inputTokens + completionTokens,
                                    null, cacheRead, cacheWrite))
                            .build())
                    .build();
        }

        Counter counter(String name) {
            return meters.find(name).counter();
        }

        /** 某个前缀下所有 Counter：用来断言「一类指标一个都不该有」。 */
        List<Meter> countersWithPrefix(String prefix) {
            return meters.getMeters().stream()
                    .filter(meter -> meter.getId().getName().startsWith(prefix))
                    .filter(meter -> meter instanceof Counter)
                    .map(meter -> (Meter) meter)
                    .toList();
        }

        /**
         * 跑一次嵌入：入参与生产一致（一次 {@code embed} 一组文本），只关心 onStop 那一半。
         *
         * @param inputTokens 这一次调用报回来的输入 token 数
         */
        void executeEmbedding(int inputTokens) {
            EmbeddingModelObservationContext context = EmbeddingModelObservationContext.builder()
                    .embeddingRequest(new EmbeddingRequest(List.of("退款多久到账"),
                            EmbeddingOptions.builder().build()))
                    .provider("qwen")
                    .build();
            context.setResponse(new EmbeddingResponse(
                    List.of(new Embedding(new float[]{0.1f, 0.2f}, 0)),
                    new EmbeddingResponseMetadata("text-embedding-v4",
                            new DefaultUsage(inputTokens, 0, inputTokens))));

            Observation observation = Observation.createNotStarted("embeddings text-embedding-v4",
                    (Supplier<EmbeddingModelObservationContext>) () -> context, registry);
            observation.start();
            try (Observation.Scope ignored = observation.openScope()) {
                // span 要到 onScopeOpened 才挂得上（handler 在那里存引用），只 start 不 openScope
                // 会让 onStop 提前 return——症状是指标一条不出现，不报错。
            }
            finally {
                observation.stop();
            }
            provider.forceFlush().join(5, TimeUnit.SECONDS);
        }

        DistributionSummary summary(String name) {
            return meters.find(name).summary();
        }

        Double spanAttribute(String key) {
            return spans.stream()
                    .map(span -> span.getAttributes().get(AttributeKey.doubleKey(key)))
                    .filter(value -> value != null)
                    .findFirst()
                    .orElse(null);
        }

        /** 按 span 名 + 属性键取字符串值。 */
        String stringSpan(String name, String key) {
            return spans.stream()
                    .filter(span -> span.getName().equals(name))
                    .map(span -> span.getAttributes().get(AttributeKey.stringKey(key)))
                    .filter(value -> value != null)
                    .findFirst()
                    .orElse(null);
        }
    }
}
