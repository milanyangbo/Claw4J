package io.github.claw4j.agent.observability.quality;

import io.github.claw4j.agent.observability.GenerationRefs;
import io.github.claw4j.agent.observability.ObservabilityProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.document.Document;
import org.springframework.core.task.SyncTaskExecutor;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 评估本身的行为：采不采、判几项、出错怎么办。
 *
 * <p>这些用例都不碰网络：分数去处是一个收 {@link QualityScoreSink.Score} 的桩。
 * 「发得出去不发得出去」是 {@link QualityReportTest} 的事——两件事混在一起，
 * 想验判得对不对就得先起一个 HTTP 服务。
 */
class QualityEvaluationTest {

    /** 这一轮的编号。 */
    private static final String EXECUTION = "exec-1";

    /** 合法的 32 位十六进制 trace id。 */
    private static final String TRACE = "4bf92f3577b34da6a3ce929d0e0e4736";

    /** 合法的 16 位十六进制 span id。 */
    private static final String SPAN = "00f067aa0ba902b7";

    @BeforeEach
    void seedGeneration() {
        // 分数要挂到某一条 generation 上，桶里先得有一对 id——真实链路里由 handler 在 onStop 写。
        GenerationRefs.mark(EXECUTION, TRACE, SPAN);
    }

    @Test
    @DisplayName("采样率为 0 时一次判分都不调：开关开着不等于每轮都花钱")
    void zeroRatioNeverJudges() {
        StubModel judge = yesModel();
        QualityEvaluation evaluation = evaluation(new ObservabilityProperties.Quality(true, 0.0), judge,
                new Collecting(), new SimpleMeterRegistry());

        evaluation.maybeEvaluate("怎么退货", "点申请退货", EXECUTION, List.of(document()));

        assertThat(judge.calls.get()).as("ratio=0 时连一次都不该打模型").isZero();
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
        ChatModel broken = new StubModel(prompt -> {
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
    private static StubModel yesModel() {
        return new StubModel(prompt -> ChatResponse.builder()
                .generations(List.of(new Generation(new AssistantMessage("YES"))))
                .build());
    }

    /** 只实现同步那一半的模型桩：两个评估器都走 {@code call}。 */
    private static class StubModel implements ChatModel {

        private final Function<Prompt, ChatResponse> onCall;

        private final AtomicInteger calls = new AtomicInteger();

        StubModel(Function<Prompt, ChatResponse> onCall) {
            this.onCall = onCall;
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            calls.incrementAndGet();
            return onCall.apply(prompt);
        }

        @Override
        public Flux<ChatResponse> stream(Prompt prompt) {
            return Flux.just(call(prompt));
        }

        @Override
        public ChatOptions getOptions() {
            return ChatOptions.builder().model("judge-stub").build();
        }
    }
}
