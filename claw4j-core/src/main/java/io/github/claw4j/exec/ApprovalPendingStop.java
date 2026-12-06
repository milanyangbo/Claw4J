package io.github.claw4j.exec;

import org.springframework.ai.model.tool.ToolCallConfirmationRequiredException;

import java.util.List;

/**
 * 「这一轮到此为止，等人工批」——待批那一刻抛它，让工具循环停下来。
 *
 * <p>继承 {@code ToolCallConfirmationRequiredException}：这是框架给「要人确认」的原生信号，
 * {@code ToolCallingAdvisor} 接住它，把这一轮做成一次普通响应，并在元数据
 * {@code spring.ai.tool-calls-awaiting-decision} 里写下哪几个调用在等。借「预算用完」那条路径是错的：
 * 它不是预算问题，是等人。
 *
 * <p>编号要跟着 tool call id 一起走：这个暂停分支不调用 {@code buildGeneration()}，正文原样保留，框架只认
 * 那几个 id，而用户必须看到「去批哪一条」。所以编号编进 id（{@link #KEY_PREFIX}），外层
 * （{@code ChatClientAgentPort}）认前缀、取出编号、把正文换成 {@link #text(String)}。
 *
 * <p>代价：这些 id 从此不是纯粹的 tool call id。将来若改用框架的恢复入口
 * （{@code ToolCallDecisions.allow(key)} + {@code executeToolCalls}），它会拿这些 key 去匹配模型当时发的
 * 调用，对不上。本仓库的恢复走冻结件，不经那条路；哪天要接框架恢复，先把编号挪到别处。
 */
public final class ApprovalPendingStop extends ToolCallConfirmationRequiredException {

    /**
     * 编号在 tool call id 位置上的前缀，形如 {@code approval:<uuid>}。
     *
     * <p>外层靠前缀认出「这条暂停是我们发的」，不用去猜 id 的形状。
     */
    public static final String KEY_PREFIX = "approval:";

    /** 审批编号，用来在文案里告诉用户「去批哪一条」。可以为 null（登记失败时没有编号）。 */
    private final String approvalId;

    /** 触发这次暂停的工具名，供排障；可能为 null。 */
    private final String toolName;

    /**
     * @param approvalId 审批编号，可以为 null
     * @param toolName   要人批的工具名，只用于排障
     */
    public ApprovalPendingStop(String approvalId, String toolName) {
        super(List.of(KEY_PREFIX + (approvalId == null ? "" : approvalId)));
        this.approvalId = approvalId;
        this.toolName = toolName;
    }

    /**
     * 这个 key 是不是我们发的，是的话取出编号。
     * @return 编号；不是我们发的（或是空编号）时为 {@code null}
     */
    public static String approvalIdOf(String key) {
        if (key == null || !key.startsWith(KEY_PREFIX)) {
            return null;
        }
        String id = key.substring(KEY_PREFIX.length());
        return id.isBlank() ? null : id;
    }

    /**
     * 审批编号。
     *
     * @return 编号；登记失败时为 null
     */
    public String approvalId() {
        return approvalId;
    }

    /**
     * 触发这次暂停的工具名。
     *
     * @return 工具名；没给时为 null
     */
    public String toolName() {
        return toolName;
    }

    /**
     * 异常消息就是用户看到的那句话。
     *
     * <p>父类的 message 是 {@code null}（它只有 id 列表），日志会打成一行空。
     *
     * @return 面向用户的文本
     */
    @Override
    public String getMessage() {
        return text(approvalId);
    }

    /**
     * 交给用户（也是模型）的那句话。
     *
     * <p>三件事必须都在：已提交审批（不是「没有执行」那种完成态）、编号（否则不知道批哪条）、批准之后框架会
     * 执行并把结果发回来（否则他以为这件事到此为止了）。
     *
     * <p>不要说成「这个动作没有执行」：那句话是过去式、完成态，批准之后叫醒文案说「已经跑完了」，这句话还
     * 留在历史里，模型常按它办——把同一条命令再发一次，于是同一条命令换一次新审批、跑第二遍。
     *
     * <p>「不要再发这条命令」写成无条件是安全的：批准即执行，前后不再冲突。
     *
     * @param approvalId 审批编号，可以为 null
     * @return 面向用户的文本
     */
    public static String text(String approvalId) {
        String head = approvalId == null || approvalId.isBlank()
                ? "已提交审批。"
                : "已提交审批（编号 " + approvalId + "）。";
        return head + "批准之后框架会执行，并把结果发回这段对话；不要再发这条命令。";
    }
}
