package io.github.claw4j.agent.observability;

import io.github.claw4j.domain.ContextKeys;
import io.github.claw4j.domain.turn.TurnEvent;
import io.github.claw4j.domain.turn.TurnEventSink;
import io.github.claw4j.exec.ApprovalPendingStop;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.ObservationView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.observation.ChatClientObservationContext;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.observation.ModelObservationContext;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;

/**
 * 把框架自己发的工具观测翻成会话事件：{@code tool.started} / {@code tool.finished}。
 *
 * <p>接的是 <b>Spring AI 自己的埋点</b>，不是我们包一层工具。{@code DefaultToolCallingManager}
 * 每次执行工具都会开一条 {@code spring.ai.tool} 观测，并把那次调用放进
 * {@code Observation#observe(Supplier)} 里跑——于是 start / stop / error 就是工具的开始、结束与失败。
 * 这里只消费（{@link ObservationHandler}），不加拦截器、不碰工具本身。
 *
 * <p>为什么不包 {@code ToolCallback}：包一层等于我们自己维护一份"工具怎么跑"的实现，
 * 框架升级后两条路会分叉；而这条观测是框架的公开契约，它自己的 span 与指标也建在上面。
 *
 * <p>会话键从祖先观测上取。工具观测的父链是"一串 advisor → {@code spring.ai.chat.client}"，
 * 那两层的上下文里都有这一轮的 {@code Prompt}，而 {@code Prompt} 的 options 上带着 {@code ToolContext}，
 * 里面的 {@link ContextKeys#CHAT_REF} 就是通道认的那个会话键（{@code PromptComposer} 写的）。
 * 链上没带就不发——事件是给人看的窗口，发错会话比不发更糟。
 *
 * <p>事件里只有工具名与耗时，没有参数、没有输出：与 ADR-0073 同一条规矩。
 */
public final class ToolEventObservationHandler implements ObservationHandler<ToolCallingObservationContext> {

    private static final Logger log = LoggerFactory.getLogger(ToolEventObservationHandler.class);

    /** 开始时刻记在观测上下文上：一对 start/stop 拿到的是同一个实例。 */
    private static final String START_NANOS = ToolEventObservationHandler.class.getName() + ".startNanos";

    /** 失败标记。{@code onError} 与 {@code onStop} 的先后由 Micrometer 定，这里只留下"发生过"。 */
    private static final String FAILED = ToolEventObservationHandler.class.getName() + ".failed";

    /** 挂起待批：既不是成功，也不该报成失败。 */
    private static final String PENDING = ToolEventObservationHandler.class.getName() + ".pending";

    /**
     * 往上找父观测最多几层。
     *
     * <p>实测这条父链要先穿过 9 个 advisor 才到 {@code spring.ai.chat.client}（2026-12-04 的
     * DEBUG 日志），所以 8 层不够。留 24 是给"advisor 再加几个"的余量；找不到就停，不在别人的
     * 对象图里转圈。
     */
    private static final int MAX_PARENT_DEPTH = 24;

    private final TurnEventSink sink;

    /**
     * 事件里带不带参数与结果（{@code claw4j.agent.tool-progress}）。
     *
     * <p>默认 {@code explain}：名字与耗时。选 {@code raw} 就表示**参数与返回会写进 HTTP 事件流**，
     * 那是部署方显式选择的事，不是这里替它决定的。
     */
    private final boolean detailed;

    /**
     * 参数摘要最多多少字符。200 够看清"它去找什么"（一个 glob、一条 SQL 的开头），
     * 又不至于把整个文件内容搬进事件流。
     */
    private static final int ARGS_MAX = 200;

    /** 结果摘要最多多少字符：比参数宽，因为"返回了什么"要看得出对错。 */
    private static final int RESULT_MAX = 500;

    /** 观测注册表：父链断掉时用它取"当前那条观测"。没有也能工作，只是少一条退路。 */
    private ObservationRegistry registry;

    /**
     * 默认档：工具名与耗时。
     *
     * @param sink 会话事件沉口
     */
    public ToolEventObservationHandler(TurnEventSink sink) {
        this(sink, false);
    }

    /**
     * @param sink 会话事件沉口
     * @param detailed 事件里带不带参数与结果（{@code claw4j.agent.tool-progress=raw}）
     */
    public ToolEventObservationHandler(TurnEventSink sink, boolean detailed) {
        this.sink = sink;
        this.detailed = detailed;
    }

    /**
     * 告诉它观测注册表在哪（装配时调一次）。
     *
     * @param registry 注册表
     */
    public void attachTo(ObservationRegistry registry) {
        this.registry = registry;
    }

    @Override
    public void onStart(ToolCallingObservationContext context) {
        String chatId = chatIdOf(context);
        if (chatId == null) {
            return;
        }
        if (context.containsKey(START_NANOS)) {
            // 同一条观测会 start 两次：框架先 start() 再 observe(...)，而 observe 内部又 start 一次
            // （2026-12-04 实跑：一次工具调用收到两个 onStart、两个 onStop）。不认这一下的话，
            // 页面上每次工具都会出两张一样的卡片。
            return;
        }
        context.put(START_NANOS, System.nanoTime());
        sink.emit(chatId, TurnEvent.TOOL_STARTED, startedText(context), null);
    }

    @Override
    public void onError(ToolCallingObservationContext context) {
        // 等审批不是失败：它没有执行、也没有出错，只是停下等人。报成"失败"会让页面上那张卡
        // 变红，而人看到红卡片不会想到"去批一下"（ADR-0053 的语义在这里的对应物）。
        if (context.getError() instanceof ApprovalPendingStop) {
            context.put(PENDING, Boolean.TRUE);
            return;
        }
        context.put(FAILED, Boolean.TRUE);
    }

    @Override
    public void onStop(ToolCallingObservationContext context) {
        String chatId = chatIdOf(context);
        if (chatId == null) {
            return;
        }
        Object started = context.remove(START_NANOS);
        if (!(started instanceof Long nanos)) {
            // 第二次 onStop：上一个已经报过了。
            return;
        }
        String took = humanDuration(System.nanoTime() - nanos);
        if (Boolean.TRUE.equals(context.get(PENDING))) {
            sink.emit(chatId, TurnEvent.APPROVAL_PENDING, nameOf(context) + " · 等你批", null);
            return;
        }
        boolean failed = Boolean.TRUE.equals(context.get(FAILED));
        sink.emit(chatId, TurnEvent.TOOL_FINISHED, finishedText(context, took, failed), null);
    }

    @Override
    public boolean supportsContext(Observation.Context context) {
        return context instanceof ToolCallingObservationContext;
    }

    private static String nameOf(ToolCallingObservationContext context) {
        return context.getToolDefinition() == null ? "工具" : context.getToolDefinition().name();
    }

    /**
     * 开始那一行：名字，{@code raw} 档再跟一段参数摘要。
     *
     * @param context 工具观测上下文
     * @return 给人看的一句话
     */
    private String startedText(ToolCallingObservationContext context) {
        String name = nameOf(context);
        if (!detailed) {
            return name;
        }
        String arguments = oneLine(context.getToolCallArguments(), ARGS_MAX);
        return arguments.isEmpty() ? name : name + " · " + arguments;
    }

    /**
     * 结束那一行：名字 · 耗时，失败时多一个"失败"，{@code raw} 档再跟一段结果摘要。
     *
     * <p>失败时不带结果：那一段是异常栈，五百个字符里没有一句是给人看的，而"失败"两个字
     * 已经把要说的说完了（详细原因在 span 与审计里）。
     *
     * @param context 工具观测上下文
     * @param took 耗时（已经格式化）
     * @param failed 是不是失败了
     * @return 给人看的一句话
     */
    private String finishedText(ToolCallingObservationContext context, String took, boolean failed) {
        StringBuilder text = new StringBuilder(nameOf(context));
        if (!took.isEmpty()) {
            text.append(" · ").append(took);
        }
        if (failed) {
            text.append(" · 失败");
        } else if (detailed) {
            String result = oneLine(context.getToolCallResult(), RESULT_MAX);
            if (!result.isEmpty()) {
                text.append(" · ").append(result);
            }
        }
        return text.toString();
    }

    /**
     * 把一段可能带换行的载荷压成一行，超长截断。
     *
     * <p>不解析、不重排：参数是模型给的 JSON，原样摆出来就够了——重排之后与"它实际传了什么"
     * 就对不上了，而这正是要看它的原因。
     *
     * @param raw 原始载荷，可为 null
     * @param max 最多保留多少字符
     * @return 一行文本；{@code raw} 为空时返回空串
     */
    private static String oneLine(String raw, int max) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String flat = raw.replaceAll("\\s+", " ").trim();
        return flat.length() <= max ? flat : flat.substring(0, max) + "…";
    }

    /**
     * 从工具观测往上找这一轮是哪个会话。
     *
     * @param context 工具观测的上下文
     * @return 会话键；链上没带就返回 null，调用方据此什么都不发
     */
    private String chatIdOf(ToolCallingObservationContext context) {
        String found = chatIdIn(context.getParentObservation());
        if (found == null && registry != null) {
            found = chatIdIn(registry.getCurrentObservation());
        }
        if (found == null) {
            log.debug("工具事件找不到会话标识，跳过：tool={}", nameOf(context));
        }
        return found;
    }

    /**
     * 顺着一条观测往上找带会话键的那一层。
     *
     * <p>父观测只给视图（{@link ObservationView}），而视图的默认实现就是那个观测自己的 Context
     * （Micrometer 的 {@code Observation#getContextView} 直接返回 {@code getContext}），
     * 所以这里能取回框架建的那份上下文。
     *
     * @param from 起点，可为 null
     * @return 会话键；找不到返回 null
     */
    private static String chatIdIn(ObservationView from) {
        ObservationView cursor = from;
        for (int depth = 0; cursor != null && depth < MAX_PARENT_DEPTH; depth++) {
            Observation.ContextView view = cursor.getContextView();
            String chatId = chatIdInContext(view);
            if (chatId != null) {
                return chatId;
            }
            cursor = view.getParentObservation();
        }
        return null;
    }

    private static String chatIdInContext(Observation.ContextView view) {
        if (view instanceof ChatClientObservationContext client && client.getRequest() != null) {
            return chatIdIn(client.getRequest().prompt());
        }
        if (view instanceof ModelObservationContext<?, ?> model && model.getRequest() instanceof Prompt prompt) {
            return chatIdIn(prompt);
        }
        return null;
    }

    private static String chatIdIn(Prompt prompt) {
        ChatOptions options = prompt == null ? null : prompt.getOptions();
        if (!(options instanceof ToolCallingChatOptions calling) || calling.getToolContext() == null) {
            return null;
        }
        Object chatId = calling.getToolContext().get(ContextKeys.CHAT_REF);
        return chatId instanceof String text && !text.isBlank() ? text : null;
    }

    /**
     * 耗时写成给人看的一句话：超过一秒用秒，否则用毫秒。
     *
     * @param nanos 纳秒差
     * @return 例如 {@code 820ms} 或 {@code 2.4s}
     */
    private static String humanDuration(long nanos) {
        long millis = nanos / 1_000_000L;
        if (millis < 1_000L) {
            return millis + "ms";
        }
        return String.format(java.util.Locale.ROOT, "%.1fs", nanos / 1_000_000_000.0);
    }
}
