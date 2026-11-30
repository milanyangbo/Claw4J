package io.github.claw4j.agent.observability.quality;

/**
 * 一个分数的去处。评估只产出 {@link Score}，写到哪里由实现决定——
 * Langfuse 的 Scores API 一条路，OTel 的 {@code gen_ai.evaluation.result} 事件另一条路。
 *
 * <p>拆成接口是为了让评估本身能脱离网络测：判得对不对与发得出去不发得出去是两件事，
 * 混在一个类里，测前者就得起一个 HTTP 服务。
 *
 * <p>实现必须**不抛异常**：评估是异步的，抛出来没有调用方接。吞掉之后各自记一条日志与计数。
 */
public interface QualityScoreSink {

    /**
     * 送出一条分数。
     *
     * @param score 分数与它要挂的位置
     */
    void accept(Score score);

    /**
     * 一次判定的结果。
     *
     * <p>字段按 OTel GenAI 语义约定取名，不是自己编的：
     * {@code gen_ai.evaluation.name} / {@code score.value} / {@code score.label}，
     * 外加「挂到哪」需要的 {@code traceId} 与 {@code spanId}（后者对应 Langfuse 的
     * {@code observationId}）。
     *
     * @param traceId  链路 id，小写十六进制
     * @param spanId   被评估的那条 generation 的 span id
     * @param name     评估项名字：{@code relevance} 或 {@code faithfulness}
     * @param value    分数，0 或 1
     * @param label    人读的标签：{@code relevant}/{@code not_relevant}/{@code pass}/{@code fail}
     */
    record Score(String traceId, String spanId, String name, double value, String label) {

        /** 相关性。 */
        public static final String RELEVANCE = "relevance";

        /** 忠实度。 */
        public static final String FAITHFULNESS = "faithfulness";
    }
}
