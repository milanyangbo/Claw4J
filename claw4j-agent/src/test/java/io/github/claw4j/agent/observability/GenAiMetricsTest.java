package io.github.claw4j.agent.observability;

import io.github.claw4j.domain.ContextKeys;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.handler.DefaultTracingObservationHandler;
import io.micrometer.tracing.otel.bridge.OtelBaggageManager;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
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

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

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
    @DisplayName("未配价格就不写 cost：不编 0，也不按别的模型估（票 13）")
    void noPricingMeansNoCost() {
        Run run = new Run(ObservabilityProperties.defaults());
        run.execute(10, 5);

        assertThat(run.spanAttribute("gen_ai.usage.cost"))
                .as("没有价格就空着；写 0 会被读成「这一轮免费」")
                .isNull();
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
        return new ObservabilityProperties(true, "", "claw4j", 1.0, Duration.ofSeconds(5), 64,
                "", "", true, null, "deepseek",
                Map.of(model, new ObservabilityProperties.ModelPrice(input, output)), null, null);
    }

    /** 跑一次模型调用，把指标与 span 都收下来。 */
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
                .observationHandler(new LlmContentObservationHandler(tracer, meters, true, langfuse, properties));
    }

        void execute(int inputTokens, int completionTokens) {
            Prompt prompt = new Prompt(List.of(new UserMessage("上周成交额多少")));
            ChatModelObservationContext model = ChatModelObservationContext.builder()
                    .prompt(prompt)
                    .provider("deepseek")
                    .build();
            model.setResponse(response(inputTokens, completionTokens));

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
            return ChatResponse.builder()
                    .generations(List.of(new Generation(new AssistantMessage("答"))))
                    .metadata(org.springframework.ai.chat.metadata.ChatResponseMetadata.builder()
                            .model("deepseek-chat")
                            .usage(new DefaultUsage(inputTokens, completionTokens))
                            .build())
                    .build();
        }

        Counter counter(String name) {
            return meters.find(name).counter();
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
