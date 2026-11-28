package io.github.claw4j.agent.observability;

import io.github.claw4j.domain.ContextKeys;
import io.github.claw4j.domain.principal.Principal;
import io.github.claw4j.model.observation.ModelReasoning;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.springframework.ai.chat.client.observation.ChatClientObservationContext;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;

/**
 * 把「这一轮问了什么、发给模型的是什么、模型想了什么、工具收到了什么」挂到 span 上，并记 token 用量。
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
 * <p>内容（提示词、思维链、工具入参与返回）受 {@code claw4j.observability.capture-content} 控制：
 * 默认开，生产上它们算业务数据，可以关。关掉之后**结构全在、只有内容是空的**——判据仍然成立。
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

    /** 工具这一档的结果：{@code ok} / {@code error}。与指标那个 outcome 标签同名同值。 */
    static final String ATTR_TOOL_OUTCOME = "claw4j.tool.outcome";

    /** 失败类型：异常类名。只回答「哪一类错」，不替代审计里的错误码。 */
    static final String ATTR_ERROR_TYPE = "error.type";

    /** 谁在问。用假名（{@code Principal.userId}），不是真实身份。 */
    static final String ATTR_USER = "claw4j.user";

    /**
     * 这一轮的编号。它原来是自建 {@code execution} span 上的属性（那层 span 删掉了），
     * 现在挂在最外层的应用 span（{@code spring_ai chat_client}）上——按它去 {@code audit_event}
     * 表里查，一次运行的每条事件都在。trace 与审计之间只有这一个键。
     */
    static final String ATTR_EXECUTION_ID = "claw4j.execution.id";

    /**
     * 工具失败时由 {@code MeteredToolCallback} 写进 observation context 的键。
     *
     * <p>为什么绕这一下：工具的异常被框架的 {@code ToolExecutionExceptionProcessor} 吞成一条工具结果，
     * 观察本身**不会出错**，span 于是显示 OK（实测过）。失败只发生在这条回调里，只有它知道，
     * 所以由它记一笔、由这里在 span 结束前读出来。
     */
    static final String CONTEXT_TOOL_FAILURE = LlmContentObservationHandler.class.getName() + ".toolFailure";

    /** 约定名：token 用量直方图。名字与标签按 OTel GenAI 语义约定，现成的看板能直接认。 */
    private static final String METRIC_TOKEN_USAGE = "gen_ai.client.token.usage";

    private final Tracer tracer;

    /** 指标注册表。没给时为 null——那就只上 span，不记指标。 */
    private final MeterRegistry meters;

    /** 要不要把内容写进 span。 */
    private final boolean captureContent;

    /**
     * @param tracer         桥接出来的 tracer
     * @param meters         指标注册表，可为 null
     * @param captureContent 是否记录提示词 / 思维链 / 工具内容
     */
    LlmContentObservationHandler(Tracer tracer, MeterRegistry meters, boolean captureContent) {
        this.tracer = tracer;
        this.meters = meters;
        this.captureContent = captureContent;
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
            Object principal = client.getRequest().context().get(ContextKeys.PRINCIPAL);
            if (principal instanceof Principal who && who.userId() != null && !who.userId().isBlank()) {
                span.tag(ATTR_USER, who.userId());
            }
        }
        if (context instanceof ChatModelObservationContext model) {
            // 这一层在 advisor 链最里面，是真正发出去的那份（已脱敏、已拼人设与口径）。
            Prompt prompt = model.getRequest();
            String full = fullTextOf(prompt);
            if (captureContent) {
                span.tag(ATTR_PROMPT, truncate(full));
            }
            // 统计不受内容开关影响：条数与长度不是内容，它们是判断「历史进没进来」的证据。
            span.tag(ATTR_PROMPT_CHARS, (long) full.length());
            span.tag(ATTR_PROMPT_MESSAGES, (long) messageCountOf(prompt));
            span.tag(ATTR_PROMPT_HISTORY, (long) historyCountOf(prompt));
        }
        if (context instanceof ToolCallingObservationContext toolCall && captureContent) {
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
            if (captureContent && reasoning != null && !reasoning.isBlank()) {
                span.tag(ATTR_REASONING, truncate(reasoning));
            }
            recordTokenUsage(model);
        }
        if (context instanceof ToolCallingObservationContext toolCall) {
            String result = toolCall.getToolCallResult();
            if (captureContent) {
                span.tag(ATTR_TOOL_RESULT, truncate(result));
            }
            // 两条失败通道都要认：
            //   ① 异常：被框架的 ToolExecutionExceptionProcessor 吞成一条工具结果，观察本身不出错，
            //      所以 MeteredToolCallback 在 catch 里往 context 上记了一笔；
            //   ② 文本：Spring AI 自带的工具（Read 等）不抛异常，直接返回 "Error: …" 字符串——
            //      实测读一个越界路径就是这么回来的，只看异常会把失败记成成功。
            Object failure = context.get(CONTEXT_TOOL_FAILURE);
            String reportedError = reportedErrorType(result);
            if (failure instanceof String type && !type.isBlank()) {
                span.tag(ATTR_TOOL_OUTCOME, "error");
                span.tag(ATTR_ERROR_TYPE, type);
                span.error(new IllegalStateException(type));
            }
            else if (reportedError != null) {
                span.tag(ATTR_TOOL_OUTCOME, "error");
                span.tag(ATTR_ERROR_TYPE, reportedError);
                span.error(new IllegalStateException(reportedError));
            }
            else {
                span.tag(ATTR_TOOL_OUTCOME, "ok");
            }
        }
    }

    /**
     * 模型调用抛出来时补一条错误类型。
     *
     * <p>框架的 span 只会被标成 error，不会说是哪一类错（限流 / 超时 / 模型不存在 / 鉴权）。
     * 没有这个属性，失败 trace 只能按时间翻，没法按原因聚合。
     *
     * @param context 出错的观察上下文；异常本身挂在这个上下文上（{@code getError()}）
     */
    @Override
    public void onError(Observation.Context context) {
        Object stored = context.get(SPAN_KEY);
        Throwable error = context.getError();
        if (stored instanceof Span span && error != null) {
            span.tag(ATTR_ERROR_TYPE, error.getClass().getSimpleName());
        }
    }

    @Override
    public boolean supportsContext(Observation.Context context) {
        return context instanceof ChatClientObservationContext
                || context instanceof ChatModelObservationContext
                || context instanceof ToolCallingObservationContext;
    }

    /**
     * 工具的返回算不算「它失败了」。
     *
     * <p>Spring AI 自带的工具不抛异常，失败以文本回来：{@code DefaultToolExecutionExceptionProcessor}
     * 把异常渲染成 {@code Error: …}，自带的 {@code Read} 越界时也是这一形状（实测）。文本是这里唯一
     * 拿得到的信号，所以按框架自己的前缀认——这是**约定**，不是猜词：前缀改了要在这一处跟着改。
     *
     * <p>值取 {@code ToolReportedError} 而不是异常类名：它不是抛出型失败，混用会让「哪类错」失真。
     *
     * @param result 工具返回内容，可为 null
     * @return 失败类型；不是失败时返回 null
     */
    private static String reportedErrorType(String result) {
        if (result == null || result.isEmpty()) {
            return null;
        }
        // 结果可能是 JSON 串（带引号），两种形状都认。
        String head = result.startsWith("\"") && result.length() > 1 ? result.substring(1) : result;
        return head.startsWith("Error:") ? "ToolReportedError" : null;
    }

    /**
     * 记一条 token 用量直方图：{@value #METRIC_TOKEN_USAGE}。
     *
     * <p>为什么要单独记：span 上的 {@code gen_ai.usage.*} 只能一条 trace 一条 trace 地看，
     * 算不了「这个模型今天花了多少」「哪个用户最贵」——那是直方图的活。
     *
     * @param model 模型调用观察上下文
     */
    private void recordTokenUsage(ChatModelObservationContext model) {
        if (meters == null || model.getResponse() == null || model.getResponse().getMetadata() == null) {
            return;
        }
        Usage usage = model.getResponse().getMetadata().getUsage();
        if (usage == null) {
            return;
        }
        String modelName = model.getResponse().getMetadata().getModel();
        recordTokens("input", usage.getPromptTokens(), modelName);
        recordTokens("output", usage.getCompletionTokens(), modelName);
    }

    /**
     * 记一档 token。
     *
     * @param kind   {@code input} 或 {@code output}
     * @param tokens 数量，可为 null（这一轮没有数，不记 0——0 会被读成「没花钱」）
     * @param model  模型名，可为 null
     */
    private void recordTokens(String kind, Integer tokens, String model) {
        if (tokens == null || tokens <= 0) {
            return;
        }
        meters.summary(METRIC_TOKEN_USAGE,
                        "gen_ai.token.type", kind,
                        "gen_ai.request.model", model == null || model.isBlank() ? "unknown" : model)
                .record(tokens);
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
     * 消息对象上不带「我是历史」的标记。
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
