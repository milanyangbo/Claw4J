package io.github.claw4j.exec;

import org.springframework.ai.model.tool.ToolCallConfirmationRequiredException;

import java.util.List;

/**
 * 「这一轮到此为止，等人工批」——待批那一刻抛它，让工具循环停下来。
 *
 * <p><b>继承 {@code ToolCallConfirmationRequiredException}（2.1 起）。</b>这是框架给"要人确认"
 * 的原生信号：{@code ToolCallingAdvisor} 接住它，把这一轮做成一次普通响应（正文是模型原来的输出），
 * 并在元数据 {@code spring.ai.tool-calls-awaiting-decision} 里写下"哪几个调用在等"。
 * 在此之前（2.0）只能借 {@code ToolCallLimitExceededException} 那条"预算用完"的路径，
 * 语义是错的——它不是预算问题，是等人。
 *
 * <p><b>为什么编号要跟着 tool call id 一起走。</b>2.1 的暂停分支<b>不</b>调用
 * {@code buildGeneration()}：正文原样保留，框架只认那几个 id。而用户必须看到"去批哪一条"。
 * 所以编号编进 id（{@link #KEY_PREFIX}），外层（{@code ChatClientAgentPort}）认前缀、取出编号、
 * 把正文换成 {@link #text(String)}。
 *
 * <p><b>代价要记：</b>这些 id 从此不是纯粹的 tool call id。如果将来改用框架的恢复入口
 * （{@code ToolCallDecisions.allow(key)} + {@code executeToolCalls}），它会拿这些 key 去匹配
 * 模型当时发的调用，对不上——本仓库的恢复走冻结件（{@code ApprovedPlanRunner}），不经那条路，
 * 所以现在成立；哪天要接框架恢复，先把编号挪到别处（例如请求级容器）。
 */
public final class ApprovalPendingStop extends ToolCallConfirmationRequiredException {

    /**
     * 编号在 tool call id 位置上的前缀。
     *
     * <p>形如 {@code approval:<uuid>}。前缀存在是为了让外层能一眼认出"这条暂停是我们发的"，
     * 而不用去猜 id 的形状。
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
     *
     * @param key 框架元数据里的一项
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
     * <p>父类的 message 是 null（它只有 id 列表），日志里会打成一行空。覆写之后，
     * 任何一个接住它的人都能直接拿到完整文案——这也是"编号没有丢"的另一处证据。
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
     * <p>三件事必须都在：<b>已提交审批</b>（不是"没有执行"那种完成态）、<b>编号</b>（否则他不知道
     * 批哪条）、<b>批准之后框架会执行并把结果发回来</b>（否则他以为这件事到此为止了）。
     *
     * <p><b>不要说成「这个动作没有执行」</b>（2026-12-05 改）。那句话说的是事实，但它是**过去式、
     * 完成态**：批准之后叫醒文案说「已经跑完了」，这句话还留在历史里，模型常按它办——把同一条命令
     * 再发一次，于是同一条命令换一次新审批、跑第二遍（recon22 实测：两个 allow-once、同一 digest、
     * 11 秒之隔、两次都执行了）。改说「已提交审批 + 批准后框架会执行、结果会发回这段对话」，
     * 前后两句说的是同一件事，模型没有理由再发。
     *
     * <p><b>为什么还留着「不要再发这条命令」</b>：ADR-0053 票 02 之前，批准之后框架要求模型
     * 原样重新发起，那时这半句必须限定成「现在」才不与后续通知打架（2026-12-01 实测：写成无条件
     * 的「不用再发一次」，批准之后模型回了一句「这次还是没有执行」，命令一次都没跑）。票 02 之后
     * 批准即执行，前后不再冲突，所以这里写成无条件的「不要再发」。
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
