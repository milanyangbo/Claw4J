package io.github.claw4j.exec;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.model.tool.ToolCallLimitExceededException;
import org.springframework.ai.model.tool.ToolExecutionResult;

import java.util.List;

/**
 * 「这一轮到此为止，等人工批」——待批那一刻抛它，让工具循环停下来。
 *
 * <p><b>为什么继承 {@code ToolCallLimitExceededException}：</b>那是 Spring AI 里唯一一条
 * 「循环停下、把当前结果直接交给客户端」的现成路径（{@code ToolCallingAdvisor} 接住它并调用
 * {@link #buildGeneration()}）。我们没有第二条路可走——普通 {@code RuntimeException} 会被
 * {@code MethodToolCallback} 包成 {@code ToolExecutionException}，再被循环转成一条工具结果，
 * 模型于是拿到第二次发言机会，说出「已经做完了」这种话（2026-12-01 实测，ADR-0053）。
 *
 * <p><b>共用父类只为复用那条停止路径，不是复用含义：</b>预算超限与转人工是两件事，
 * 将来框架给出真正的「中断」原语时，这里应该换过去。
 *
 * <p><b>文案为什么要在这里覆写：</b>父类生成的是一句英文（
 * {@code Tool call limit (N) exceeded for tool '…'}），而用户要看到的是中文的审批编号。
 * 覆写之后，这句话就是用户这一轮看到的全部内容——模型没有机会再补一句别的。
 */
public final class ApprovalPendingStop extends ToolCallLimitExceededException {

    /** 审批编号，用来在文案里告诉用户「去批哪一条」。可以为 null（登记失败时没有编号）。 */
    private final String approvalId;

    /**
     * @param approvalId 审批编号，可以为 null
     * @param toolName   要人批的工具名，用于文案与排障
     */
    public ApprovalPendingStop(String approvalId, String toolName) {
        super(toolName == null ? "?" : toolName, 1, partial(toolName));
        this.approvalId = approvalId;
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
     * 这一轮交给用户的那句话：正文直接由 {@link #text(String)} 给出。
     *
     * <p>覆写它就不再需要外层替换正文——父类生成的是框架那句英文
     * （{@code Tool call limit (N) exceeded for tool '…'}），而用户要看到的是中文的审批编号。
     *
     * @return 生成结果，正文即固定文案
     */
    @Override
    public Generation buildGeneration() {
        return new Generation(new AssistantMessage(text(approvalId)));
    }

    /**
     * 交给用户（也是模型）的那句话。
     *
     * <p>三件事必须都在：<b>没有执行</b>（不能让人以为做完了）、<b>编号</b>（否则他不知道批哪条）、
     * <b>批准之后会继续</b>（否则他以为这件事到此为止了）。
     *
     * <p><b>为什么还留着「现在」两个字</b>：这句话说的是<b>待批这一刻</b>——此刻别重发。
     * ADR-0053 票 02 之前，批准之后框架会要求模型<b>原样重新发起</b>，那时这半句是为了不与
     * 后续那条通知打架才加的（2026-12-01 实测：写成无条件"不用再发一次"，批准之后模型回了
     * 一句"这次还是没有执行"，命令一次都没跑）。票 02 之后批准即执行、叫醒文案变成
     * "不要再跑一次"，两句不再冲突，但这半句本身仍然准确，所以不动它。
     *
     * @param approvalId 审批编号，可以为 null
     * @return 面向用户的文本
     */
    public static String text(String approvalId) {
        String head = approvalId == null || approvalId.isBlank()
                ? "这个动作没有执行，已经登记成一条审批请求。"
                : "这个动作没有执行，已经登记成一条审批请求（编号 " + approvalId + "）。";
        return head + "现在不用重复发起；批准之后才会执行。";
    }

    private static ToolExecutionResult partial(String toolName) {
        // 父类要一份「部分结果」，我们不用它（buildGeneration 已覆写），给一份空的最小件，
        // 避免依赖父类在 null 上的行为。
        return ToolExecutionResult.builder().conversationHistory(List.of()).build();
    }
}
