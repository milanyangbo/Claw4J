package io.github.claw4j.agent.observability;

import io.opentelemetry.api.baggage.Baggage;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.ReadWriteSpan;
import io.opentelemetry.sdk.trace.ReadableSpan;
import io.opentelemetry.sdk.trace.SpanProcessor;

/**
 * 把会话与用户从 baggage 拷到**每一条** span 上（票 10）。
 *
 * <p>为什么要有这一层：OTel 的 session 语义约定要求 session id 出现在该 session 生命期内产生的
 * **所有** span 上，不是只在根上。而根 span 之外的层（advisor、模型、工具、RAG、MCP）彼此不知道
 * 这一轮是谁在问——它们是 Spring AI 的 observation 产出的，我们不逐层手写。
 *
 * <p><b>为什么是 baggage 而不是 ThreadLocal</b>：ThreadLocal 在 reactor 与线程池上会丢，
 * 表现是「同步路径都对、流式那条全是空」。baggage 跟着 OTel 的 Context 走，是这类属性的标准载体。
 *
 * <p>键名用 OTel 语义约定名（{@code session.id} / {@code user.id}），不是某个后端的私有键：
 * Langfuse 对这两组都认，Jaeger 那边也能直接按人/会话看。
 *
 * <p>baggage 会跨进程传播（对 MCP server 的 HTTP 调用会带 {@code baggage} 头）。值只有假名与会话键，
 * 接外部 MCP 之前要按合规口径重新评估。
 */
public final class SessionBaggageSpanProcessor implements SpanProcessor {

    /** OTel 语义约定：会话唯一标识（Development，opt-in）。 */
    public static final String SESSION_ID = "session.id";

    /** OTel 语义约定：用户唯一标识（Development）。本项目放的是假名。 */
    public static final String USER_ID = "user.id";

    /**
     * 新 span 开始时，从父上下文里的 baggage 取两个键写成属性。
     *
     * @param parentContext 新 span 的父上下文（baggage 从这儿来）
     * @param span          刚开始的 span
     */
    @Override
    public void onStart(Context parentContext, ReadWriteSpan span) {
        Baggage baggage = Baggage.fromContext(parentContext);
        copy(baggage, span, SESSION_ID);
        copy(baggage, span, USER_ID);
    }

    /**
     * 一个键有值就写。空值不写：attribute 写空串等于告诉后端「这个会话叫空」，比没有更糟。
     *
     * @param baggage 父上下文的 baggage
     * @param span    目标 span
     * @param key     键名
     */
    private static void copy(Baggage baggage, ReadWriteSpan span, String key) {
        String value = baggage.getEntryValue(key);
        if (value != null && !value.isBlank()) {
            span.setAttribute(key, value);
        }
    }

    /** 结束时不做事：属性在 {@link #onStart} 已经写完。 */
    @Override
    public void onEnd(ReadableSpan span) {
    }

    /** 需要 {@link #onStart}：这是唯一能改属性的时机（span 结束后属性就封了）。 */
    @Override
    public boolean isStartRequired() {
        return true;
    }

    /** 不需要 {@link #onEnd}。 */
    @Override
    public boolean isEndRequired() {
        return false;
    }

    /** 没有缓冲，flush 无事可做。 */
    @Override
    public CompletableResultCode shutdown() {
        return CompletableResultCode.ofSuccess();
    }

    /** 同上。 */
    @Override
    public CompletableResultCode forceFlush() {
        return CompletableResultCode.ofSuccess();
    }
}
