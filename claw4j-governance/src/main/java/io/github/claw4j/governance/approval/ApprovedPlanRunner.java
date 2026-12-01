package io.github.claw4j.governance.approval;

/**
 * 批准之后由<b>框架</b>执行那次调用（ADR-0053 裁决 2）。
 *
 * <p>为什么需要这一层：原来的做法是叫醒模型、让它把同一次调用<b>原样重发</b>，再由闸去兑现。
 * 那条路上有两处必然的失败：模型没重发（实测：批准三次、一次都没跑成）、以及模型改了参数
 * （指纹对不上，等于没有批准）。参数在登记那一刻就冻结进 {@code frozen_plan} 了，执行端
 * 根本不需要模型再抄一遍。
 *
 * <p><b>执行必须走工具回调，不能绕过去直接跑命令</b>：审批询问点在工具内部
 * （{@code SandboxedExecBackend} 问端口），绕不过去；而闸要认"这次已经批过"，靠的是
 * 上下文里那个批准编号。自己另开一条执行路径，审计里的 {@code approval_id} 就得另写一遍。
 *
 * <p>实现方要保证：用<b>发起人</b>身份执行（不是审批人）、异步执行（{@code decide()} 是 HTTP
 * 入口，命令可能跑几分钟）、失败照常抛出来（失败也只进审计，不改终态）。
 */
public interface ApprovedPlanRunner {

    /**
     * 跑一次已经批准的计划。
     *
     * @param plan 冻结件与来处
     * @return 工具的返回内容
     * @throws RuntimeException 执行失败（沙箱拒绝、工具抛错、参数对不上）
     */
    String run(Approved plan);

    /**
     * 一次要执行的调用。
     *
     * @param approvalId 审批编号——闸靠它认出"这次已经批过"，审计里的 {@code approval_id} 也从它来
     * @param toolName 工具名
     * @param argsJson 冻结住的参数（exec 是 {@code {"cwd":…,"command":…}}，其它工具是参数原文）
     * @param owner 发起人（审批的归属人，也是执行身份）
     * @param sessionKey 原会话键
     * @param channel 原通道
     * @param chatRef 原对话地址
     */
    record Approved(String approvalId, String toolName, String argsJson, String owner, String sessionKey,
                    String channel, String chatRef) {
    }
}
