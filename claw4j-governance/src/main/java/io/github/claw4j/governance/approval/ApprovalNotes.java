package io.github.claw4j.governance.approval;

import io.github.claw4j.domain.ApprovalChoice;
import io.github.claw4j.domain.ApprovalVerdict;

/**
 * 审批链上说给人听的那几句话（票 05）。
 *
 * <p><b>为什么单独一层</b>：这些是纯函数——只决定"这句话怎么说"，不碰库、不调度、
 * 不知道一条请求是怎么落下来的。留在 {@link JdbcApprovals} 里时，那个类要同时读两件事：
 * 这条链怎么走、每一句话怎么写。改措辞于是混进改流程的 diff 里，评审时看不出哪一半是行为变化。
 *
 * <p><b>为什么 {@code denialTrailer} 不在这里</b>：它的入参是那一侧的控制流
 * （{@code Reached}：说到了哪一步），跟着 {@code wake()} 走。为了搬一句话把控制流枚举也拽出来，
 * 是为整齐制造耦合。
 *
 * <p><b>这些话本身就是契约的一部分</b>：待批时框架截断本轮、正文由 {@code ApprovalPendingStop}
 * 给出，模型没有第二次发言机会（ADR-0053）。批准之后这几句同理——它们是用户与模型看到的全部。
 * 改这里的字，等于改行为。
 */
final class ApprovalNotes {

    private ApprovalNotes() {
    }

    /**
     * 批下来那一刻回给操作者的话。
     *
     * <p>{@code allow-always} 只有真的写进放行表才能说"下次不再问"——写零条却这么说，
     * 是在让点按钮的人以为一件事发生了而它没有。
     *
     * @param decision 结论档位
     * @param written 真正写进放行表的条数
     * @return 回给操作者的那句
     */
    static String approvedText(ApprovalChoice decision, int written) {
        String head = "已经批准，正在执行；结果会发回那段对话。";
        if (decision == ApprovalChoice.ALLOW_ALWAYS) {
            head += written > 0
                    ? "这条命令段已经持久放行，下次不再问。"
                    : "但“以后都放行”没写进放行表（见日志），下次还会问。";
        }
        return head;
    }

    /**
     * 执行成功之后交给模型的话。
     *
     * <p>照 OpenClaw 的 follow-up 口径：说清已经做完、别重跑、给出精确结果，然后**接着把这轮做完**。
     * 缺"别重跑"那一句，模型会把同一件事再做一遍——而这一条的批准已经用掉了；
     * 缺"接着做"那一句，它把叫醒读成"最后一问"，汇报完就收工，
     * 同一轮里剩下没做的步骤再没人做（2026-12-04 第 11 次实跑：登记完台账就停了，
     * 给客户的说明和每月作业都没做）。
     *
     * @param toolName 工具名
     * @param decision 结论档位
     * @param written 写进放行表的条数
     * @param result 工具的真实输出
     * @return 叫醒文案
     */
    static String executedNote(String toolName, ApprovalChoice decision, int written,
                               String result) {
        StringBuilder text = new StringBuilder("[已执行] 工具 ").append(toolName)
                .append(" 已经跑完了，结果在下面。不要再跑一次。");
        if (decision == ApprovalChoice.ALLOW_ALWAYS && written > 0) {
            text.append("这次选的是“以后都放行”：同一条命令段不再需要审批。");
        }
        return text.append("\n精确结果：\n").append(result == null ? "（没有输出）" : result)
                .append("\n接着把这轮还没做完的做完；已经做完的步骤不要重做，全部做完再回答用户。")
                .toString();
    }

    /**
     * 执行失败之后交给模型的话。
     *
     * <p>失败也算用掉（一次性凭证按"尝试"计数）：不说清这一点，模型会自己重试，而它那次调用
     * 已经没有批准可兑了。
     *
     * @param toolName 工具名
     * @param failure 失败原因
     * @return 叫醒文案
     */
    static String failedNote(String toolName, RuntimeException failure) {
        return "[执行失败] 工具 " + toolName + " 批准之后执行失败了："
                + failure.getClass().getSimpleName() + "。这次批准已经用掉，重试要重新发起审批。"
                + "\n向用户说明这一件没有成功，不要自己重复发起这一件；别的该做的继续做。";
    }

    /**
     * 拒绝之后回给操作者的那一句。
     *
     * @param toolName 工具名
     * @param reason 拒绝理由，可为 null
     * @return 回给操作者的话
     */
    static String deniedText(String toolName, String reason) {
        StringBuilder text = new StringBuilder("已拒绝，工具 ").append(toolName).append(" 的这次操作不会执行。");
        if (reason != null && !reason.isBlank()) {
            text.append("理由：").append(Visible.of(reason)).append('。');
        }
        return text.toString();
    }

    /**
     * 拒绝之后交给模型的这句话。
     *
     * <p>四句对着 OpenClaw 的 {@code buildExecDeniedFollowupPrompt}：没有执行、不要重试、没有新输出、
     * 不引用早先的输出，最后是向用户说明为什么。第五句是本仓加的（ADR 见票 02 的裁决来源）：
     * <b>「为什么」只有一个来源</b>——上面那段人写的理由；没有理由时就是"没人写"，不许替人补，
     * 也不许把这次拒绝解释成系统的内部机制。
     *
     * <p>两种情形分开写而不是一句通吃：没有理由时上面根本不存在「理由：」那一段，
     * 一句"照上面那段说"就落空了，模型只能自己补一个——那正是要防的事。
     *
     * @param toolName 工具名
     * @param reason 拒绝理由，可为 null
     * @return 交给模型的文本
     */
    static String deniedNote(String toolName, String reason) {
        boolean hasReason = reason != null && !reason.isBlank();
        StringBuilder text = new StringBuilder("[审批被拒] 工具 ").append(toolName)
                .append(" 的这次调用没有执行，也不会有新的输出。不要再重试同一个调用，")
                .append("也不要引用早先任何一次执行的输出。");
        if (hasReason) {
            text.append("理由（人写的原文）：").append(Visible.of(reason)).append('。')
                    .append("向用户说明这次调用没有执行、以及为什么；不要声称拿到了新的结果。")
                    .append("「为什么」只能照上面那段人写的说，没有别的来源。");
        }
        else {
            text.append("这次拒绝没有人写理由。向用户说明这次调用没有执行、而且没人写理由；")
                    .append("不要声称拿到了新的结果，也不要替人补一个理由。");
        }
        return text.append("不要把这次拒绝解释成框架、工具或脚本内部的校验或保护机制")
                .append("——那是在替系统编一个它没有的能力。")
                .toString();
    }

    /**
     * 资格不合格那句话。两档分开说，因为下一步不同。
     *
     * @param refused 拒绝的原因
     * @return 回给操作者的话
     */
    static String refusalText(ApprovalVerdict refused) {
        if (refused == ApprovalVerdict.SELF_APPROVAL) {
            return "这条请求是你自己提的，不能自己批——自行批准等于没有审批。找名单里的另一个人点。";
        }
        return "你不在审批人名单里（claw4j.approval.approvers），这条请求得由名单里的人点。";
    }
}
