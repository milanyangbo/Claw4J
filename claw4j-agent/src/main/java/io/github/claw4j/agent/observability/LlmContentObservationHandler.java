package io.github.claw4j.agent.observability;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.tracing.Span;
import io.github.claw4j.domain.ContextKeys;
import io.micrometer.tracing.Tracer;
import org.springframework.ai.chat.client.observation.ChatClientObservationContext;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.chat.prompt.Prompt;

import java.lang.reflect.Method;

/**
 * 把「这一轮到底问了什么、最后发给模型的是什么、模型想了什么」挂到 span 上。
 *
 * <p>为什么还要这一层：bridge 那个 handler 只负责开/关 span 与打标签（模型名、token 那些
 * {@code gen_ai.*}），**它不记内容**——语义约定里没有「prompt 全文」这一项。而排查「为什么没检索
 * 工具」要的恰恰是内容：用户原话、拼完之后的完整提示词、模型的思维链。这三样只有拿得到
 * {@code Observation.Context} 的这一层能取。
 *
 * <p>执行顺序有讲究：它必须注册在 {@code DefaultTracingObservationHandler} **之后**。handler 的
 * {@code onStart} 按注册顺序调用、{@code onStop} 逆序调用，所以「官方先建 span 并设为当前」→
 * 「我们往上写内容」→「我们最后补响应」→「官方结束 span」。
 *
 * <p>截断到 {@value #MAX_CHARS} 字符：一条提示词几万字符是常态，整份塞进 span 会把后端打爆，
 * 而排障看前四千字足够判断「某段上下文到底在不在」。
 */
final class LlmContentObservationHandler implements ObservationHandler<Observation.Context> {

    /** 单个属性的上限。超了截断并注明原长度。 */
    private static final int MAX_CHARS = 4000;

    /** 把 onStart 时的 span 存下来：onStop 时它已经不是「当前 span」了。 */
    private static final String SPAN_KEY = LlmContentObservationHandler.class.getName() + ".span";

    /** 用户原话挂这个键。 */
    static final String ATTR_QUERY = "claw4j.query";

    /** 拼完之后真正发给模型的那份。 */
    static final String ATTR_PROMPT = "claw4j.prompt";

    /** 模型的思维链（DeepSeek 的 reasoning_content）。没有就是没有，不补空串。 */
    static final String ATTR_REASONING = "claw4j.reasoning";

    /**
     * 这一轮的编号。它原来是自建 {@code execution} span 上的属性（那层 span 删掉了），
     * 现在挂在最外层的应用 span（{@code spring_ai chat_client}）上——按它去 {@code audit_event}
     * 表里查，一次运行的每条事件都在。trace 与审计之间只有这一个键。
     */
    static final String ATTR_EXECUTION_ID = "claw4j.execution.id";

    private final Tracer tracer;

    LlmContentObservationHandler(Tracer tracer) {
        this.tracer = tracer;
    }

    @Override
    public void onStart(Observation.Context context) {
        Span span = tracer.currentSpan();
        if (span == null) {
            return;
        }
        context.put(SPAN_KEY, span);
        if (context instanceof ChatClientObservationContext client) {
            // 这一层在最外面，request 里是用户原话（还没被 advisor 改写）。
            span.tag(ATTR_QUERY, truncate(userTextOf(client.getRequest().prompt())));
            // 编号由 PromptComposer 用 spec.param 塞进请求上下文，这里取回来落到根上。
            Object executionId = client.getRequest().context().get(ContextKeys.EXECUTION_ID);
            if (executionId instanceof String id && !id.isBlank()) {
                span.tag(ATTR_EXECUTION_ID, id);
            }
        }
        if (context instanceof ChatModelObservationContext model) {
            // 这一层在 advisor 链最里面，是真正发出去的那份（已脱敏、已拼人设与口径）。
            span.tag(ATTR_PROMPT, truncate(fullTextOf(model.getRequest())));
        }
    }

    @Override
    public void onStop(Observation.Context context) {
        Object stored = context.get(SPAN_KEY);
        if (!(stored instanceof Span span)) {
            return;
        }
        if (context instanceof ChatModelObservationContext model) {
            String reasoning = reasoningOf(model.getResponse());
            if (reasoning != null && !reasoning.isBlank()) {
                span.tag(ATTR_REASONING, truncate(reasoning));
            }
        }
    }

    @Override
    public boolean supportsContext(Observation.Context context) {
        return context instanceof ChatClientObservationContext
                || context instanceof ChatModelObservationContext;
    }

    /**
     * 最后一条 user 消息：这才是「用户问的那句话」，前面的 system 与历史都不算。
     *
     * @param prompt 这一轮的提示词
     * @return 用户原话；没有 user 消息时是空串
     */
    private static String userTextOf(Prompt prompt) {
        if (prompt == null || prompt.getInstructions() == null) {
            return "";
        }
        for (int i = prompt.getInstructions().size() - 1; i >= 0; i--) {
            Message message = prompt.getInstructions().get(i);
            if (message.getMessageType() == MessageType.USER) {
                return message.getText() == null ? "" : message.getText();
            }
        }
        return "";
    }

    /**
     * 整份提示词（人设 + 口径 + 历史 + 这一问）。逐条带角色，读起来才知道哪段是谁说的。
     *
     * @param prompt 这一轮的提示词
     * @return 渲染后的全文
     */
    private static String fullTextOf(Prompt prompt) {
        if (prompt == null || prompt.getInstructions() == null) {
            return "";
        }
        StringBuilder rendered = new StringBuilder();
        for (Message message : prompt.getInstructions()) {
            rendered.append('[').append(message.getMessageType()).append("] ")
                    .append(message.getText() == null ? "" : message.getText())
                    .append('\n');
        }
        return rendered.toString();
    }

    /**
     * 思维链。用反射取：{@code DeepSeekAssistantMessage} 在 {@code claw4j-model} 那侧，
     * agent 模块不该依赖某个供应商的适配器。
     *
     * @param response 模型响应，可为 null
     * @return 思维链；这家模型没有这一项时是 null
     */
    private static String reasoningOf(ChatResponse response) {
        if (response == null || response.getResult() == null) {
            return null;
        }
        AssistantMessage output = response.getResult().getOutput();
        if (output == null) {
            return null;
        }
        try {
            Method getReasoning = output.getClass().getMethod("getReasoningContent");
            Object value = getReasoning.invoke(output);
            return value instanceof String text ? text : null;
        }
        catch (ReflectiveOperationException absent) {
            // 不是 DeepSeek 那种带思考的响应：没有这项，属正常。
            return null;
        }
    }

    /**
     * 截断到 {@value #MAX_CHARS} 字符，并在末尾注明原长度——「被截了」这件事必须看得见，
     * 否则读的人会以为提示词就这么多。
     *
     * @param text 原文，可为 null
     * @return 截断后的文本
     */
    private static String truncate(String text) {
        if (text == null) {
            return "";
        }
        if (text.length() <= MAX_CHARS) {
            return text;
        }
        return text.substring(0, MAX_CHARS) + "…（已截断：原文 " + text.length() + " 字符）";
    }
}
