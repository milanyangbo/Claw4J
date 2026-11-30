package io.github.claw4j.agent.observability.quality;

import io.github.claw4j.agent.observability.GenerationRefs;
import io.github.claw4j.agent.observability.ObservabilityProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.evaluation.FactCheckingEvaluator;
import org.springframework.ai.chat.evaluation.RelevancyEvaluator;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.ai.document.Document;
import org.springframework.ai.evaluation.EvaluationRequest;
import org.springframework.ai.evaluation.EvaluationResponse;
import org.springframework.ai.evaluation.Evaluator;
import org.springframework.core.task.TaskExecutor;

import java.util.List;

/**
 * 1% 采样的质量评估：判一次「答案有没有回应问题」（相关性）与「答案有没有超出检索原文」
 * （忠实度），结果交给 {@link QualityScoreSink}。
 *
 * <p><b>两把尺子都用框架自带的</b>，不自己写判分逻辑：
 * <ul>
 *   <li>相关性用 {@link RelevancyEvaluator}，但换掉默认模板——它默认判的是「回答与 context 是否
 *       一致」，那是忠实度。只引 {@code {query}} 与 {@code {response}} 才是「答有没有回应问」。</li>
 *   <li>忠实度用 {@link FactCheckingEvaluator}。注意它的 {@code getScore()} **恒为 0**
 *       （源码就是 {@code new EvaluationResponse(passing, "", …)}），唯一真的是 {@code isPass}，
 *       所以分数从那个布尔映射，不读它的 score 字段。</li>
 * </ul>
 *
 * <p><b>异步</b>：判一次要多打一次模型，放在回答路径上等于把用户的等待时间加长。用容器里现成的
 * {@link TaskExecutor}，拿不到就不评——不自己起线程池。
 *
 * <p><b>没有 trace 就不评</b>：分数要挂到某一轮的具体 generation 上，没有 traceId/spanId 就没有
 * 挂的位置，编一个出来只会把看板上出现一批对不上的分数。
 */
public class QualityEvaluation {

    private static final Logger log = LoggerFactory.getLogger(QualityEvaluation.class);

    /**
     * 相关性模板。**不引 {@code {context}}**：引了它就变成「答案与原文一致」，与忠实度判的是
     * 同一件事。评估器 render 时仍会传 context（它写死了三个键），多余参数被忽略。
     */
    private static final String RELEVANCE_PROMPT = """
            判断下面的回答有没有真正回应用户的问题。
            只回答 YES 或 NO，不要解释。

            问题：
            {query}

            回答：
            {response}

            回答：
            """;

    /** 分数 0/1 的门槛：评估器答 YES 时给 1，其余一律 0。 */
    private static final double PASSING = 1.0;

    private final ObservabilityProperties.Quality quality;

    /** 异步执行器，可为 null（那时一次都不评）。 */
    private final TaskExecutor executor;

    private final List<QualityScoreSink> sinks;

    private final MeterRegistry meters;

    /** 相关性评估器；没有 judge 模型时为 null。 */
    private final Evaluator relevance;

    /** 忠实度评估器；没有 judge 模型时为 null。 */
    private final Evaluator faithfulness;

    /**
     * @param quality  开关与采样率
     * @param executor 异步执行器，可为 null
     * @param judge    判分模型（取 utility 角色），可为 null
     * @param sinks    分数去处，可为空列表
     * @param meters   指标注册表，可为 null
     */
    public QualityEvaluation(ObservabilityProperties.Quality quality,
                             TaskExecutor executor,
                             ChatModel judge,
                             List<QualityScoreSink> sinks,
                             MeterRegistry meters) {
        this.quality = quality;
        this.executor = executor;
        this.sinks = sinks == null ? List.of() : List.copyOf(sinks);
        this.meters = meters;
        if (judge == null) {
            this.relevance = null;
            this.faithfulness = null;
        }
        else {
            // 两个评估器各自一个 Builder：Builder 是可变的，共用一个容易在建第二个时带上第一个的状态。
            this.relevance = RelevancyEvaluator.builder()
                    .chatClientBuilder(ChatClient.builder(judge))
                    .promptTemplate(new PromptTemplate(RELEVANCE_PROMPT))
                    .build();
            this.faithfulness = FactCheckingEvaluator.builder(ChatClient.builder(judge)).build();
        }
    }

    /**
     * 这一轮要不要评，要评就丢给异步执行器。
     *
     * @param query       用户原话
     * @param answer      最终回答
     * @param executionId 这一轮的编号，用来取 generation 的 trace/span
     * @param documents   这一轮注入的检索段落；空表示没有可判的原文（只判相关性）
     */
    public void maybeEvaluate(String query, String answer, String executionId, List<Document> documents) {
        if (!quality.enabled()) {
            return;
        }
        if (query == null || query.isBlank() || answer == null || answer.isBlank()) {
            skip("empty");
            return;
        }
        if (executor == null || relevance == null) {
            skip("no_judge");
            return;
        }
        if (Math.random() >= quality.sampleRatio()) {
            return;
        }
        GenerationRefs.Ref ref = GenerationRefs.of(executionId);
        if (ref == null) {
            skip("no_trace");
            return;
        }
        List<Document> context = documents == null ? List.of() : documents;
        executor.execute(() -> judge(query, answer, context, ref));
    }

    /**
     * 真正跑两个判定。异常一律吞掉：这是异步任务，抛出去没人接，还会把执行器的线程带走。
     *
     * @param query     用户原话
     * @param answer    回答
     * @param documents 检索原文
     * @param ref       分数要挂的位置
     */
    private void judge(String query, String answer, List<Document> documents, GenerationRefs.Ref ref) {
        try {
            EvaluationResponse relevanceResponse =
                    relevance.evaluate(new EvaluationRequest(query, documents, answer));
            emit(ref, QualityScoreSink.Score.RELEVANCE, relevanceResponse.getScore() >= PASSING
                    ? PASSING : 0.0);

            // 没有检索原文就没有「忠实于什么」可言。这一条不是省成本，是判据不存在。
            if (documents.isEmpty()) {
                return;
            }
            EvaluationResponse faithfulnessResponse =
                    faithfulness.evaluate(new EvaluationRequest(documents, answer));
            emit(ref, QualityScoreSink.Score.FAITHFULNESS, faithfulnessResponse.isPass() ? PASSING : 0.0);
        }
        catch (RuntimeException failure) {
            // 判分模型挂了不该让调用方看见：它是可观测性的旁路，不是业务链路的一环。
            count("claw4j.quality.failed", null);
            log.warn("质量评估失败（这一轮跳过，不影响回答）：{}", failure.toString());
        }
    }

    /**
     * 送出一条分数。分数与标签一一对应：0 一律配「否」的那一档，避免出现 0 却写 relevant。
     *
     * @param ref   trace/span
     * @param name  评估项
     * @param value 0 或 1
     */
    private void emit(GenerationRefs.Ref ref, String name, double value) {
        boolean passing = value >= PASSING;
        String label = switch (name) {
            case QualityScoreSink.Score.RELEVANCE -> passing ? "relevant" : "not_relevant";
            default -> passing ? "pass" : "fail";
        };
        QualityScoreSink.Score score =
                new QualityScoreSink.Score(ref.traceId(), ref.spanId(), name, value, label);
        for (QualityScoreSink sink : sinks) {
            try {
                sink.accept(score);
            }
            catch (RuntimeException failure) {
                count("claw4j.quality.failed", null);
                log.warn("分数没送出去（{}）：{}", name, failure.toString());
            }
        }
        count("claw4j.quality.judged", name);
    }

    /**
     * 记一次「这一轮没评」。分开原因是为了能回答「分数变少了，是关掉了还是没 trace」。
     *
     * @param reason 原因
     */
    private void skip(String reason) {
        count("claw4j.quality.skipped", reason);
    }

    /**
     * @param name  指标名
     * @param value {@code tag} 值；null 表示这条指标不带标签
     */
    private void count(String name, String value) {
        if (meters == null) {
            return;
        }
        Counter.Builder builder = Counter.builder(name);
        if (value != null) {
            builder.tag("name", value);
        }
        builder.register(meters).increment();
    }
}
