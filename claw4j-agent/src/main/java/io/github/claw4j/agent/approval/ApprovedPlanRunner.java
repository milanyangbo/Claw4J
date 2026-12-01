package io.github.claw4j.agent.approval;

/**
 * 批准之后由<b>框架</b>执行那次调用（ADR-0053 裁决 2）。
 *
 * <p>为什么需要这一层：原来的做法是叫醒模型、让它把同一次调用<b>原样重发</b>，再由闸去兑现。
 * 那条路上有两处必然的失败：模型没重发（实测：批准三次、一次都没跑成）、以及模型改了参数
 * （指纹对不上，等于没有批准）。参数在登记那一刻就冻结进 {@code frozen_plan} 了，执行端
 * 根本不需要模型再抄一遍。
 *
 * <p><b>执行也必须走工具回调，而不是绕过去直接跑命令</b>：闸里"先兑现再登记"的顺序
 * （{@code redeem} → {@code allowOnce}）负责消费那条一次性批准、把 {@code approval_id}
 * 交给审计、逐字符比对冻结件。自己另开一条执行路径，这三件事就各写一遍。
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
     * <p>只带执行必需的东西：工具名、冻结住的参数、发起人身份、原对话的地址。
     * 不带审批编号——编号在审计那一侧，由闸从兑现里拿到，不从这里传。
     *
     * @param toolName 工具名
     * @param argsJson 冻结住的参数（exec 是 {@code {"cwd":…,"command":…}}，其它工具是参数原文）
     * @param owner 发起人（审批的归属人，也是执行身份）
     * @param sessionKey 原会话键
     * @param channel 原通道
     * @param chatRef 原对话地址
     * @param principalSnapshot 发起人快照的原文
     */
    record Approved(String toolName, String argsJson, String owner, String sessionKey,
                    String channel, String chatRef, String principalSnapshot) {
    }
}
