package io.github.claw4j.agent.turn;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.Locale;

/**
 * 这一轮的过程给不给人看、看到多细。两个键都挂在 {@code claw4j.agent} 下，与
 * {@link io.github.claw4j.agent.persona.AgentProperties} 同一个前缀——它们是"这个部署的 Agent
 * 怎么跑"的一部分，不是通道的偏好（IM 通道一条都不看这两个值）。
 *
 * <p>形状照 OpenClaw 的两处：{@code agents.defaults.reasoningDefault}（{@code on | off | stream}）
 * 与 {@code agents.defaults.toolProgressDetail}（{@code explain | raw}）。
 *
 * <p><b>为什么收成 String 再自己解析，而不是直接绑枚举：</b>枚举绑不上时，Spring 抛的那句话是
 * "Failed to bind properties under 'claw4j.agent'" 加一长串反射路径，看的人得先知道有这个键
 * 才能对号；而这里的解析失败直接说 {@code claw4j.agent.reasoning=on 不支持，取值只有 off 与
 * stream}，还带一句为什么。配错的人需要的是这一句。
 *
 * @param reasoning 推理（思维链）的档位；{@link #REASONING_OFF} 或 {@link #REASONING_STREAM}，
 *                  默认 {@link #REASONING_STREAM}
 * @param toolProgress 工具事件的详细程度；{@link #TOOL_PROGRESS_EXPLAIN} 或
 *                    {@link #TOOL_PROGRESS_RAW}，默认 {@link #TOOL_PROGRESS_EXPLAIN}
 */
@ConfigurationProperties("claw4j.agent")
public record TurnVisibilityProperties(String reasoning, String toolProgress) {

    /** 不发推理事件。 */
    public static final String REASONING_OFF = "off";

    /**
     * 边生成边把推理推给页面。
     *
     * <p>默认值。这是本仓的取舍，不是照搬：OpenClaw 默认 {@code off}（它的终端用户多数时候不需要
     * 看推理），而 demo 页面就是给人看"这一轮怎么走的"，默认关掉等于这个能力不存在。
     */
    public static final String REASONING_STREAM = "stream";

    /** 工具事件只有名字与耗时。 */
    public static final String TOOL_PROGRESS_EXPLAIN = "explain";

    /** 工具事件带参数与结果摘要（截断）。 */
    public static final String TOOL_PROGRESS_RAW = "raw";

    /** 配置项名，报错时要能点名。 */
    private static final String REASONING_KEY = "claw4j.agent.reasoning";

    /** 配置项名，报错时要能点名。 */
    private static final String TOOL_PROGRESS_KEY = "claw4j.agent.tool-progress";

    public TurnVisibilityProperties {
        reasoning = parse(REASONING_KEY, reasoning, REASONING_STREAM, REASONING_OFF, REASONING_STREAM);
        toolProgress = parse(TOOL_PROGRESS_KEY, toolProgress, TOOL_PROGRESS_EXPLAIN,
                TOOL_PROGRESS_EXPLAIN, TOOL_PROGRESS_RAW);
    }

    /**
     * 要不要发推理事件。
     *
     * @return 档位是 {@link #REASONING_STREAM} 时为 true
     */
    public boolean reasoningVisible() {
        return REASONING_STREAM.equals(reasoning);
    }

    /**
     * 工具事件要不要带参数与结果。
     *
     * @return 档位是 {@link #TOOL_PROGRESS_RAW} 时为 true
     */
    public boolean toolProgressDetailed() {
        return TOOL_PROGRESS_RAW.equals(toolProgress);
    }

    /**
     * 不配任何东西时的形态：推理开、工具只报名字。
     *
     * @return 默认值
     */
    public static TurnVisibilityProperties defaults() {
        return new TurnVisibilityProperties(REASONING_STREAM, TOOL_PROGRESS_EXPLAIN);
    }

    /**
     * 解析一个档位：不配取默认，拼错在绑定期就炸。
     *
     * <p>不做"看起来像就认"的模糊匹配（{@code on} 不会被当成 {@code stream}）：
     * {@code on} 是 OpenClaw 的第三档，它要保留历史，本仓没做——静默降级成 stream 会让
     * "配了不生效"藏起来，而这正是 AGENTS.md「拼错不回落」要挡的那件事。
     *
     * @param key 配置项名
     * @param raw 配的值，可为 null
     * @param fallback 没配时的默认值
     * @param allowed 允许的取值
     * @return 规范化后的取值（小写）
     */
    private static String parse(String key, String raw, String fallback, String... allowed) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        for (String candidate : allowed) {
            if (candidate.equals(value)) {
                return value;
            }
        }
        throw new IllegalArgumentException(key + "=" + raw.trim() + " 不支持：取值只有 "
                + String.join(" 与 ", allowed) + "（" + hintOf(key) + "）");
    }

    /**
     * 给一句"为什么没有那个值"。
     *
     * @param key 配置项名
     * @return 一句解释
     */
    private static String hintOf(String key) {
        if (REASONING_KEY.equals(key)) {
            return "on 要把推理作为独立消息存进历史，本仓还没做；不写就是 stream";
        }
        return "raw 会把工具参数与返回写进 HTTP 事件流，默认 explain 是有意的";
    }
}
