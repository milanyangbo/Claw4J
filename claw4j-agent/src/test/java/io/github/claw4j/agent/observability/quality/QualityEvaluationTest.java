package io.github.claw4j.agent.observability.quality;

import com.sun.net.httpserver.HttpServer;
import io.github.claw4j.agent.FixedChatModel;
import io.github.claw4j.agent.observability.GenerationRefs;
import io.github.claw4j.agent.observability.ObservabilityAutoConfiguration;
import io.github.claw4j.agent.observability.ObservabilityProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.logs.LogRecordProcessor;
import io.opentelemetry.sdk.logs.ReadWriteLogRecord;
import io.opentelemetry.sdk.logs.SdkLoggerProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.task.SyncTaskExecutor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.Document;
import org.springframework.core.task.SyncTaskExecutor;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 质量评估这一件事的两半：判得对不对、发得对不对。
 *
 * <p>前半（{@code zeroRatioNeverJudges} 起）不碰网络：分数去处是一个收
 * {@link QualityScoreSink.Score} 的桩。后半（{@code scoreCarriesTraceAndObservation} 起）
 * 断言的是**发出去的那一份**——一个真实收一遍 HTTP body，一个接一个 log processor 取事件。
 * 只断言常量等于字面量证明不了任何事，常量写错了测试照样绿。
 *
 * <p>两半 2026-11-30 合成一份：它们守的是同一个功能的两个出口，拆开之后改一处报文
 * 要去两个文件里找对应断言。
 */
class QualityEvaluationTest {

    /** 这一轮的编号。 */
    private static final String EXECUTION = "exec-1";

    /** 合法的 32 位十六进制 trace id。 */
    private static final String TRACE = "4bf92f3577b34da6a3ce929d0e0e4736";

    /** 合法的 16 位十六进制 span id。 */
    private static final String SPAN = "00f067aa0ba902b7";

    private HttpServer server;

    @BeforeEach
    void seedGeneration() {
        // 分数要挂到某一条 generation 上，桶里先得有一对 id——真实链路里由 handler 在 onStop 写。
        GenerationRefs.mark(EXECUTION, TRACE, SPAN);
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("容器里有两个 TaskExecutor 时装配仍建得起来：按名字取，不按类型")
    void wiringSurvivesTwoTaskExecutors() {
        // 2026-11-30 的启动事故：quality 默认打开之后，这个 bean 才第一次被创建，
        // 而它按类型要 TaskExecutor——applicationTaskExecutor 与 taskScheduler 两个都算。
        new ApplicationContextRunner()
                .withUserConfiguration(ObservabilityAutoConfiguration.class)
                .withBean("applicationTaskExecutor", SyncTaskExecutor.class)
                .withBean("taskScheduler", SyncTaskExecutor.class)
                .withPropertyValues(
                        "claw4j.observability.enabled=true",
                        "claw4j.observability.quality.enabled=true")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).hasSingleBean(QualityEvaluation.class);
                });
    }

    // ---------------------------------------------------------------- 判得对不对

    @Test
    @DisplayName("采样率为 0 时一次判分都不调：开关开着不等于每轮都花钱")
    void zeroRatioNeverJudges() {
        FixedChatModel judge = yesModel();
        QualityEvaluation evaluation = evaluation(new ObservabilityProperties.Quality(true, 0.0), judge,
                new Collecting(), new SimpleMeterRegistry());

        evaluation.maybeEvaluate("怎么退货", "点申请退货", EXECUTION, List.of(document()));

        assertThat(judge.prompts()).as("ratio=0 时连一次都不该打模型").isEmpty();
    }

    @Test
    @DisplayName("命中采样时两项各得一个 1：相关性看答案，忠实度看原文")
    void sampledTurnScoresBothJudges() {
        Collecting sink = new Collecting();
        QualityEvaluation evaluation = evaluation(new ObservabilityProperties.Quality(true, 1.0), yesModel(),
                sink, new SimpleMeterRegistry());

        evaluation.maybeEvaluate("怎么退货", "点申请退货", EXECUTION, List.of(document()));

        assertThat(sink.scores).extracting(QualityScoreSink.Score::name)
                .containsExactly(QualityScoreSink.Score.RELEVANCE, QualityScoreSink.Score.FAITHFULNESS);
        assertThat(sink.scores).extracting(QualityScoreSink.Score::value)
                .as("judge 答 YES 时两个都是 1").containsExactly(1.0, 1.0);
        assertThat(sink.scores).extracting(QualityScoreSink.Score::label)
                .containsExactly("relevant", "pass");
        assertThat(sink.scores).extracting(QualityScoreSink.Score::traceId).containsOnly(TRACE);
        assertThat(sink.scores).extracting(QualityScoreSink.Score::spanId)
                .as("挂的是被评估的那条 generation，不是 trace").containsOnly(SPAN);
    }

    @Test
    @DisplayName("没有检索原文时只判相关性：没有「忠实于什么」可判")
    void withoutDocumentsOnlyRelevanceRuns() {
        Collecting sink = new Collecting();
        QualityEvaluation evaluation = evaluation(new ObservabilityProperties.Quality(true, 1.0), yesModel(),
                sink, new SimpleMeterRegistry());

        evaluation.maybeEvaluate("怎么退货", "点申请退货", EXECUTION, List.of());

        assertThat(sink.scores).extracting(QualityScoreSink.Score::name)
                .containsExactly(QualityScoreSink.Score.RELEVANCE);
    }

    @Test
    @DisplayName("判分模型抛错不外抛，只记一次失败：它是旁路，不是业务链路")
    void judgeFailureIsCountedNotThrown() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        ChatModel broken = new FixedChatModel(prompt -> {
            throw new IllegalStateException("judge 挂了");
        });
        QualityEvaluation evaluation = evaluation(new ObservabilityProperties.Quality(true, 1.0), broken,
                new Collecting(), meters);

        assertThatCode(() -> evaluation.maybeEvaluate("怎么退货", "点申请退货", EXECUTION, List.of(document())))
                .as("异步任务里抛出来没人接，还会把执行器的线程带走").doesNotThrowAnyException();
        assertThat(meters.get("claw4j.quality.failed").counter().count()).isEqualTo(1.0);
    }

    @Test
    @DisplayName("没有 utility 模型时跳过并计数，不报错")
    void skippedWithoutUtilityModel() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        QualityEvaluation evaluation = evaluation(new ObservabilityProperties.Quality(true, 1.0), null,
                new Collecting(), meters);

        evaluation.maybeEvaluate("怎么退货", "点申请退货", EXECUTION, List.of(document()));

        assertThat(meters.get("claw4j.quality.skipped").tag("name", "no_judge").counter().count())
                .as("「关掉了」与「没有模型」要能分开看").isEqualTo(1.0);
    }

    // ---------------------------------------------------------------- 发得对不对

    @Test
    @DisplayName("Scores 报文带 traceId、observationId、0/1 与 BOOLEAN")
    void scoreCarriesTraceAndObservation() throws IOException {
        List<String> bodies = new CopyOnWriteArrayList<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(LangfuseScoreSink.SCORES_PATH, exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] empty = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, empty.length);
            exchange.getResponseBody().write(empty);
            exchange.close();
        });
        server.start();
        LangfuseScoreSink sink = new LangfuseScoreSink(
                "http://127.0.0.1:" + server.getAddress().getPort(), "pk-lf-test", "sk-lf-test");

        sink.accept(new QualityScoreSink.Score(TRACE, SPAN, QualityScoreSink.Score.RELEVANCE, 1.0, "relevant"));

        assertThat(bodies).hasSize(1);
        assertThat(bodies.getFirst())
                .as("observationId 决定这条分数挂在哪一次推理上；少了它就只剩 trace 级")
                .contains("\"traceId\":\"" + TRACE + "\"")
                .contains("\"observationId\":\"" + SPAN + "\"")
                .contains("\"name\":\"relevance\"")
                .contains("\"dataType\":\"BOOLEAN\"");
    }

    @Test
    @DisplayName("事件名与三个属性名逐字对得上语义约定")
    void eventFollowsSemconvNames() {
        List<ReadWriteLogRecord> records = new CopyOnWriteArrayList<>();
        SdkLoggerProvider provider = SdkLoggerProvider.builder()
                .addLogRecordProcessor(new LogRecordProcessor() {
                    @Override
                    public void onEmit(Context context, ReadWriteLogRecord logRecord) {
                        records.add(logRecord);
                    }
                })
                .build();
        OtelEventSink sink = new OtelEventSink(provider);

        sink.accept(new QualityScoreSink.Score(TRACE, SPAN, QualityScoreSink.Score.FAITHFULNESS, 0.0, "fail"));

        assertThat(records).hasSize(1);
        ReadWriteLogRecord record = records.getFirst();
        assertThat(record.getEventName())
                .as("名字是标准里 MUST 的那个").isEqualTo("gen_ai.evaluation.result");
        assertThat(record.getAttribute(AttributeKey.stringKey("gen_ai.evaluation.name")))
                .isEqualTo("faithfulness");
        assertThat(record.getAttribute(AttributeKey.doubleKey("gen_ai.evaluation.score.value")))
                .isEqualTo(0.0);
        assertThat(record.getAttribute(AttributeKey.stringKey("gen_ai.evaluation.score.label")))
                .as("0 分必须配 fail，不能是 0 却写 pass").isEqualTo("fail");
        assertThat(record.getSpanContext().getTraceId())
                .as("事件要指向被评估的那条 trace，否则分数无处可归").isEqualTo(TRACE);
        assertThat(record.getSpanContext().getSpanId()).isEqualTo(SPAN);
        provider.close();
    }

    private static QualityEvaluation evaluation(ObservabilityProperties.Quality quality, ChatModel judge,
                                                QualityScoreSink sink, SimpleMeterRegistry meters) {
        // 同步执行器：异步那条路径在测试里要能一眼跑完，不然断言就得等。
        return new QualityEvaluation(quality, new SyncTaskExecutor(), judge, List.of(sink), meters);
    }

    private static Document document() {
        return new Document("退货请点申请，七个工作日内退款。");
    }

    /** 收分数用的桩。 */
    private static final class Collecting implements QualityScoreSink {

        private final List<Score> scores = new ArrayList<>();

        @Override
        public void accept(Score score) {
            scores.add(score);
        }
    }

    /** 一律答 YES 的判分模型。 */
    private static FixedChatModel yesModel() {
        return new FixedChatModel(prompt -> ChatResponse.builder()
                .generations(List.of(new Generation(new AssistantMessage("YES"))))
                .build());
    }
}
