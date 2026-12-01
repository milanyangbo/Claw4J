package io.github.claw4j.tool;

/**
 * 几个内建工具的名字，单点定义。
 *
 * <p><b>为什么需要这一层</b>：工具名有两类读者。实现方在 {@code @Tool(name = …)} 上写它
 * （{@code ScheduleTools} 三个、{@code AgentToolsAutoConfiguration} 的待办），
 * 策略方在「谁不许用哪个」的清单里读它（{@code ToolPolicyAssembler} 的子代理禁项）。
 * 两个读者分处两个模块时，后一个没法 import 前一个——那会成为反向依赖（ADR-0055 第 4 条）。
 *
 * <p>把名字放到这里，两处引用同一个常量：实现方改名时策略方跟着变，而不是变成
 * 「清单里还剩一个没人认识的名字，表现是子代理忽然能建定时任务」。
 *
 * <p><b>只放名字，不放行为</b>：认工具、装配工具的那些类仍然在各自的地方。这里若是长出一个判断，
 * 它就又变成一层需要理解的中间物。
 */
public final class BuiltinToolNames {

    /** 建定时任务。子代理永远禁——对位 OpenClaw 的 {@code cron}，它那张表里所有子 Agent 都禁。 */
    public static final String SCHEDULE_TASK = "schedule_task";

    /** 列定时任务。同上。 */
    public static final String LIST_SCHEDULES = "list_schedules";

    /** 撤一个定时任务。同上。 */
    public static final String CANCEL_SCHEDULE = "cancel_schedule";

    /**
     * 外置计划。子代理也禁：卡属于「用户对话所在的那一段」，子代理写它会覆盖父的那张
     * （见 {@code ProgressCardCallback}）。
     */
    public static final String TODO = "TodoWrite";

    private BuiltinToolNames() {
    }
}
