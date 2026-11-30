package io.github.claw4j.agent.observability.quality;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.logs.Logger;
import io.opentelemetry.api.logs.LoggerProvider;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.SpanContext;
import io.opentelemetry.api.trace.TraceFlags;
import io.opentelemetry.api.trace.TraceState;
import io.opentelemetry.context.Context;

/**
 * 把分数发成 OTel 事件 {@code gen_ai.evaluation.result}。
 *
 * <p>名字与属性名逐字照 OTel GenAI 语义约定（Development 状态），不自造：
 * <ul>
 *   <li>{@code gen_ai.evaluation.name}（必填）</li>
 *   <li>{@code gen_ai.evaluation.score.value}（double）</li>
 *   <li>{@code gen_ai.evaluation.score.label}（{@code relevant}/{@code not_relevant}/{@code pass}/{@code fail}）</li>
 * </ul>
 * {@code gen_ai.evaluation.explanation} 不写：两个评估器都不给解释文本（源码里就是空串），
 * 编一段出来等于伪造。
 *
 * <p><b>事件不是 span event</b>：评估在另一个线程、回答之后发生，那时原 span 已经结束，
 * 往它身上 addEvent 会被 SDK 丢掉。走 logs 管道的 {@code setEventName}——按语义约定，
 * 事件的承载就是 log record；用 {@code setContext} 把原 span 的 Context 装进去，
 * 这样 traceId/spanId 仍指向被评估的那次推理。
 *
 * <p><b>今天没有后端收它</b>：Jaeger 的 {@code /v1/logs} 是 404，langfuse-lite 是 501，
 * Langfuse 官方只收 traces。所以这条出口单独配、默认不发；代码与报文格式按标准做全，
 * 等有 collector 或 Loki 那类后端时只改配置。
 */
public class OtelEventSink implements QualityScoreSink {

    /** 事件名。语义约定里 MUST 就是这个。 */
    static final String EVENT_NAME = "gen_ai.evaluation.result";

    /** 评估项名字。 */
    static final AttributeKey<String> ATTR_NAME = AttributeKey.stringKey("gen_ai.evaluation.name");

    /** 分数。 */
    static final AttributeKey<Double> ATTR_VALUE = AttributeKey.doubleKey("gen_ai.evaluation.score.value");

    /** 人读的标签。 */
    static final AttributeKey<String> ATTR_LABEL = AttributeKey.stringKey("gen_ai.evaluation.score.label");

    /** instrumentation 名。后端按它区分「这批事件是谁发的」。 */
    private static final String INSTRUMENTATION = "io.github.claw4j.quality";

    private final Logger logger;

    /**
     * @param provider logs 的 provider；没有 logs 出口时装配层不会建这个对象
     */
    public OtelEventSink(LoggerProvider provider) {
        this.logger = provider.get(INSTRUMENTATION);
    }

    @Override
    public void accept(Score score) {
        logger.logRecordBuilder()
                .setContext(contextOf(score))
                .setEventName(EVENT_NAME)
                .setAttribute(ATTR_NAME, score.name())
                .setAttribute(ATTR_VALUE, score.value())
                .setAttribute(ATTR_LABEL, score.label())
                .emit();
    }

    /**
     * 把一个分数还原成「被评估那次推理」的 Context。
     *
     * <p>两个 id 已经是十六进制串了，这里只做一次 {@link SpanContext#create}，不碰任何 live span——
     * 那个 span 早就结束了，但它留下的 id 仍然有效。
     *
     * @param score 分数
     * @return 带 span 的 Context
     */
    private static Context contextOf(Score score) {
        SpanContext spanContext = SpanContext.create(score.traceId(), score.spanId(),
                TraceFlags.getSampled(), TraceState.getDefault());
        return Context.root().with(Span.wrap(spanContext));
    }
}
