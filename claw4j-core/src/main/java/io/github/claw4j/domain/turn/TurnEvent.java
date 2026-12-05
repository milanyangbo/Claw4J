package io.github.claw4j.domain.turn;

import java.time.Instant;

/**
 * 一条会话事件：这一轮正在发生什么，是给"看的人"看的。
 *
 * <p>它不是消息，也不落库。消息只有 {@code ai_session_event} 一份（ADR-0072 裁决一），
 * 这里多存一份就是两份真相。所以进程重启之后，事件流是空的，能看的是已经落定的消息。
 *
 * <p>{@code seq} 在会话内单调，客户端拿它去重与排序；不跨会话比较，它没有全局含义。
 *
 * @param chatId 会话标识（通道解析出来的那个，就是 {@code InboundMessage#chatId()}）
 * @param seq 会话内自增，从 1 开始
 * @param type 见本类的常量
 * @param text 正文：文本增量是那一块字，其它类型是给人看的一句话
 * @param executionId 这一轮的编号（ADR-0027）；通道给得出来就带上，收尾那条一定有
 * @param at 事件发生时刻；快照那条是这一轮**开始**的时刻，前端拿它算计时
 */
public record TurnEvent(String chatId, long seq, String type, String text, String executionId, Instant at) {

    /** 这一轮开始。 */
    public static final String RUN_STARTED = "run.started";

    /**
     * 订阅建立时的第一条：现在是什么状态。
     *
     * <p>对应 OpenClaw 的启动状态那一层——重连之后客户端要先知道"还在跑还是已经完了"，
     * 再去等后面的增量。{@code text} 是 {@code idle} 或阶段名（{@code starting} / {@code executing}）。
     */
    public static final String RUN_SNAPSHOT = "run.snapshot";

    /** 一块正文。 */
    public static final String TEXT_DELTA = "text.delta";

    /**
     * 一块推理（思维链）。{@code text} 就是这一块推理原文。
     *
     * <p>照 OpenClaw 的 {@code /reasoning stream}：边想边推，结束即停，不进历史
     * （事件流本来就不落库，ADR-0072）。哪一帧有它取决于模型——不返回思维链的那家不会有
     * 这条事件，而不是发一堆空串。
     *
     * <p>与 {@link #TEXT_DELTA} 同一条流、同一个 chatId：页面据此把"它在想"和"它在说"
     * 排成先后，而不是两路各排各的。
     */
    public static final String THINKING_DELTA = "thinking.delta";

    /** 这一轮正常结束，{@code executionId} 与整段文本都在这条上。 */
    public static final String RUN_FINISHED = "run.finished";

    /** 这一轮失败。文本是给人看的原因，不是堆栈。 */
    public static final String RUN_FAILED = "run.failed";

    /**
     * 一次工具执行开始了。{@code text} 是工具名。
     *
     * <p>不带参数、不带输出：参数里有路径、有 SQL、有要执行的那条命令，输出里有业务数据，
     * 而这条流是写在 HTTP 上给页面看的（与 OpenClaw 的 Control UI 同一条规矩——它只显示
     * 网关明确公开的进度文本，不用参数推导）。
     */
    public static final String TOOL_STARTED = "tool.started";

    /** 一次工具执行结束了。{@code text} 是"名字 · 耗时"，失败时多一个" · 失败"。 */
    public static final String TOOL_FINISHED = "tool.finished";

    /** 有工具在等人批。{@code text} 是那一句给人看的等待说明。 */
    public static final String APPROVAL_PENDING = "approval.pending";

    /**
     * 有题在等人答。{@code text} 是"N 个问题 · 等你答"。
     *
     * <p>只报"有题了"，不带题面：题面走 {@code GET /api/chat/questions}，答复的形状校验
     * （ADR-0074 的 invalid 那一套）也在那条路上，搬一份到事件里等于两处判同一件事。
     */
    public static final String QUESTION_PENDING = "question.pending";

    /** 空闲：没有活动的一轮。 */
    public static final String IDLE = "idle";

    /** 已提交、还没出第一块。 */
    public static final String PHASE_STARTING = "starting";

    /** 已经在出正文。 */
    public static final String PHASE_EXECUTING = "executing";
}
