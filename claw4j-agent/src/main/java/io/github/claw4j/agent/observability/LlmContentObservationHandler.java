package io.github.claw4j.agent.observability;

import io.github.claw4j.domain.ContextKeys;
import io.github.claw4j.model.observation.ModelReasoning;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.springframework.ai.chat.client.observation.ChatClientObservationContext;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;

/**
 * 把「这一轮到底问了什么、最后发给模型的是什么、模型想了什么」挂到 span 上。
 *
 * <p>为什么还要这一层：bridge 那个 handler 只负责开/关 span 与打标签（模型名、token 那些
 * {@code gen_ai.*}），**它不记内容**——语义约定里没有「prompt 全文」这一项。而排查「为什么没检索
 * 工具」要的恰恰是内容：用户原话、拼完之后的完整提示词、模型的思维链。这三样只有拿得到
 * {@code Observation.Context} 的这一层能取。
 *
 * <p><b>为什么写在 {@code onScopeOpened} 而不是 {@code onStart}</b>：bridge 那个 handler 在
 * {@code onStart} 里建 span，但要到 {@code onScopeOpened} 才把它设成「当前 span」。在 {@code onStart}
 * 里读 {@code tracer.currentSpan()} 拿到的是**父** span——症状是工具入参挂到了 advisor 上、提示词挂到了
 * {@code call} 上，而且不报错，看起来像属性丢了一半。原长度、入参、原话都放这里；
 * 返回与思维链要等 {@code onStop}（那时才有结果），用的仍是这里存下的那段 span。
 *
 * <p>截断到 {@value #MAX_CHARS} 字符：一条提示词几万字符是常态，整份塞进 span 会把后端打爆，
 * 而排障看前四千字足够判断「某段上下文到底在不在」。
 */
final class LlmContentObservationHandler implements ObservationHandler<Observation.Context> {

    /** 单个属性的上限。超了截断并注明原长度。 */
    private static final int MAX_CHARS = 4000;

    /**
     * 超长时保留的**头**与**尾**。
     *
     * <p>只留头是个坑：RAG 片段与历史都排在提问之前，一超上限，被切掉的恰好是「这次问了什么」。
     * 所以头留一段（人设、口径、工具清单在那儿），尾留一大段（注入的资料 + 这一问）。
     */
    private static final int HEAD_CHARS = 1200;

    /** 见 {@link #HEAD_CHARS}。 */
    private static final int TAIL_CHARS = 2600;

    /** 把 scope 打开时那段 span 存下来：onStop 时它已经不在 scope 上了。 */
    private static final String SPAN_KEY = LlmContentObservationHandler.class.getName() + ".span";

    /** 用户原话挂这个键。 */
    static final String ATTR_QUERY = "claw4j.query";

    /** 拼完之后真正发给模型的那份。 */
    static final String ATTR_PROMPT = "claw4j.prompt";

    /** 模型的思维链（DeepSeek 的 reasoning_content）。没有就是没有，不补空串。 */
    static final String ATTR_REASONING = "claw4j.reasoning";

    /** 这一轮真正发给模型的提示词有几条消息、共多少字符（截断前的真实长度）。 */
    static final String ATTR_PROMPT_MESSAGES = "claw4j.prompt.messages";

    /** 其中属于上下文的条数（不算 system 与最后那条 user）——这就是「带了几条历史」。 */
    static final String ATTR_PROMPT_HISTORY = "claw4j.prompt.history_messages";

    /** 提示词总字符数（截断前的真实值）。凭它判断截断有没有发生。 */
    static final String ATTR_PROMPT_CHARS = "claw4j.prompt.chars";

    /** 工具这次收到的参数（JSON 原文，截断）。 */
    static final String ATTR_TOOL_ARGUMENTS = "claw4j.tool.arguments";

    /** 工具这次返回的内容（截断）。空返回就是空串——那是证据，不要省。 */
    static final String ATTR_TOOL_RESULT = "claw4j.tool.result";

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
    public void onScopeOpened(Observation.Context context) {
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
            Prompt prompt = model.getRequest();
            String full = fullTextOf(prompt);
            span.tag(ATTR_PROMPT, truncate(full));
            span.tag(ATTR_PROMPT_CHARS, (long) full.length());
            span.tag(ATTR_PROMPT_MESSAGES, (long) messageCountOf(prompt));
            span.tag(ATTR_PROMPT_HISTORY, (long) historyCountOf(prompt));
        }
        if (context instanceof ToolCallingObservationContext toolCall) {
            // 入参这会儿就有了；返回要等 onStop（那时才执行完）。
            span.tag(ATTR_TOOL_ARGUMENTS, truncate(toolCall.getToolCallArguments()));
        }
    }

    @Override
    public void onStop(Observation.Context context) {
        Object stored = context.get(SPAN_KEY);
        if (!(stored instanceof Span span)) {
            return;
        }
        if (context instanceof ChatModelObservationContext model) {
            String reasoning = ModelReasoning.of(model.getResponse());
            if (reasoning != null && !reasoning.isBlank()) {
                span.tag(ATTR_REASONING, truncate(reasoning));
            }
        }
        if (context instanceof ToolCallingObservationContext toolCall) {
            // 空返回也记：模型说"我查了"、工具其实回了个空，这两种情况必须分得开。
            span.tag(ATTR_TOOL_RESULT, truncate(toolCall.getToolCallResult()));
        }
    }

    @Override
    public boolean supportsContext(Observation.Context context) {
        return context instanceof ChatClientObservationContext
                || context instanceof ChatModelObservationContext
                || context instanceof ToolCallingObservationContext;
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
     * 截断到 {@value #MAX_CHARS} 字符：**留头也留尾**，中间标注省略了多少。
     *
     * <p>只留头（原来的做法）在多轮 + 开 RAG 时会把「这一问」切掉——实测 4017 字符的第二轮，
     * 提问正好落在被切掉的那半，排障时最想看的东西没了。头留人设与工具清单，尾留注入资料与提问。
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
        int omitted = text.length() - HEAD_CHARS - TAIL_CHARS;
        return text.substring(0, HEAD_CHARS)
                + "\n\n…（省略 " + omitted + " 字符）…\n\n"
                + text.substring(text.length() - TAIL_CHARS)
                + "\n…（全文 " + text.length() + " 字符）";
    }

    /**
     * 提示词里的消息条数。
     *
     * @param prompt 这一轮的提示词
     * @return 条数；没有提示词时为 0
     */
    private static int messageCountOf(Prompt prompt) {
        return prompt == null || prompt.getInstructions() == null ? 0 : prompt.getInstructions().size();
    }

    /**
     * 上下文条数：不算 system，也不算最后那条 user——剩下的是历史。
     *
     * <p>「带了几条历史」这个问题只能这么数：历史与 system 都是 advisor 注入的普通消息，
     * 消息对象上不带"我是历史"的标记。
     *
     * @param prompt 这一轮的提示词
     * @return 历史条数
     */
    private static int historyCountOf(Prompt prompt) {
        if (prompt == null || prompt.getInstructions() == null) {
            return 0;
        }
        int counted = 0;
        int size = prompt.getInstructions().size();
        for (int i = 0; i < size; i++) {
            Message message = prompt.getInstructions().get(i);
            if (message.getMessageType() == MessageType.SYSTEM) {
                continue;
            }
            boolean lastUser = i == size - 1 && message.getMessageType() == MessageType.USER;
            if (lastUser) {
                continue;
            }
            counted++;
        }
        return counted;
    }
}
