package io.github.claw4j.domain.port;

import io.github.claw4j.domain.ApprovalChoice;
import io.github.claw4j.domain.ApprovalVerdict;
import io.github.claw4j.domain.principal.Principal;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * 审批的全部内容，按 OpenClaw 的三个概念排：<b>请求</b>（{@link #ask}）、<b>裁决</b>
 * （{@link #decide} / {@link #find}）、<b>记录</b>（{@link #expireDue}）。
 *
 * <p>三个概念一个端口：它们共享同一张表、同一个"还挂着且没过期"的判据，拆成多个类型时，
 * 每多一层就多一处"改了一边忘了另一边"——卡片推出去了但没登记、登记了但没判
 * allow-always，都是这种形状的错，而且都不报错。
 *
 * <p>它<b>没有</b>「兑现一条批准」这个方法（ADR-0053 裁决 2）：批准与消费是同一刻发生的，
 * 执行由框架照着冻结件自己跑，不存在"谁来兑"这个环节。曾经有过一版 {@code redeem}，
 * 它服务的是"模型重新发一次同样的调用"那条路，那条路已经不存在了。
 *
 * <p>实现在 Agent 模块（要落库、要推卡片、要在结论之后回那段对话开新一轮）；入口在通道
 * （HTTP 与飞书卡片调 {@link #decide}）。放在 {@code domain.port} 是因为 {@code channel → core}
 * 这条边（ADR-0010）：通道不能认识 Agent 的实现类。
 */
public interface Approvals {

    /**
     * 登记一条待批请求，并把它推到那段对话里。
     *
     * @param ask 待批请求
     * @return 审批编号。空表示没记下来——调用方仍然要拦下这次调用，只是没有编号可以回给用户
     */
    Optional<String> ask(Ask ask);

    /**
     * 落一个人的决定：先判他有没有资格，再落终态，最后回那段对话开新一轮。
     *
     * @param approvalId 审批编号
     * @param approver 点按钮的人的 {@code userId}
     * @param choice 结论档位
     * @param reason 拒绝理由，可为 {@code null}
     * @return 结论与回给操作者的那句话
     */
    Result decide(String approvalId, String approver, ApprovalChoice choice, String reason);

    /**
     * 读一条请求现在的样子，给卡片与接口渲染。
     *
     * @param approvalId 审批编号
     * @return 待批视图；编号为空或读不出来时为 empty
     */
    Optional<Pending> find(String approvalId);

    /**
     * 列出还挂着的请求。
     *
     * <p>为什么要它：{@link #find} 要求调用方先有编号，而编号只出现在待批那一轮的文案和事件里。
     * 值班脚本、看板、以及"我刚发起的那件卡在哪一步"都拿不到编号，只能直连数据库——那等于把
     * 审批表的结构当成对外接口。这里列出来的每一行与 {@link #find} 是同一个形状。
     *
     * @param query 过滤条件，为 {@code null} 时等价于 {@link PendingQuery#all()}
     * @return 按发起时间倒序的待批列表；一条都没有时为空列表
     */
    List<Pending> pending(PendingQuery query);

    /**
     * 收下一个"批一次 / 拒"的决定。
     *
     * <p>留这个方法是因为绝大多数入口只有两个按钮（接口与脚本），它们不需要表达
     * {@link ApprovalChoice#ALLOW_ALWAYS}。写成默认方法而不是要求每个入口都传三档：
     * 入口越简单，越不该逼它认识它用不到的档位。
     *
     * @param approvalId 审批编号
     * @param approver 谁批的
     * @param approved true 批准（只这一次），false 拒绝
     * @param reason 拒绝的理由
     * @return 结论与给人看的补充说明
     */
    default Result decide(String approvalId, String approver, boolean approved, String reason) {
        return decide(approvalId, approver, approved ? ApprovalChoice.ALLOW_ONCE : ApprovalChoice.DENY, reason);
    }

    /**
     * 这条请求从哪段对话来、发起人是谁。
     *
     * @param sessionKey 会话键（含段），可以为 {@code null}
     * @param channel 卡片与结论的投递通道，可以为 {@code null}
     * @param chatRef 通道内的地址，可以为 {@code null}
     * @param principal 发起人，可以为 {@code null}（那时这条请求不会自动续跑）
     */
    record Origin(String sessionKey, String channel, String chatRef, Principal principal) {
    }

    /**
     * 一条待批请求。
     *
     * @param executionId 哪一轮发起的，可以为 {@code null}
     * @param owner 发起人
     * @param toolName 工具名
     * @param argsDigest 参数指纹（exec 是冻结件的摘要，其他工具是规范化参数的摘要）
     * @param argsText 给人看的原文；落库前由实现脱敏并截断
     * @param origin 来处，可以为 {@code null}
     * @param frozenPlan 冻结件（JSON），只有 exec 会写
     * @param allowAlways 这条请求接不接受"以后都放行"
     */
    record Ask(String executionId, String owner, String toolName, String argsDigest, String argsText,
               Origin origin, String frozenPlan, boolean allowAlways) {

        /**
         * 不接受"以后都放行"的那一档：没有持久放行落点的审批都走它。
         *
         * @param executionId 哪一轮发起的，可以为 {@code null}
         * @param owner 发起人
         * @param toolName 工具名
         * @param argsDigest 参数指纹
         * @param argsText 给人看的原文
         * @param origin 来处，可以为 {@code null}
         * @param frozenPlan 冻结件，可以为 {@code null}
         */
        public Ask(String executionId, String owner, String toolName, String argsDigest, String argsText,
                   Origin origin, String frozenPlan) {
            this(executionId, owner, toolName, argsDigest, argsText, origin, frozenPlan, false);
        }

        /**
         * 既没有冻结件、也不接受长期放行的那一档。
         *
         * @param executionId 哪一轮发起的，可以为 {@code null}
         * @param owner 发起人
         * @param toolName 工具名
         * @param argsDigest 参数指纹
         * @param argsText 给人看的原文
         * @param origin 来处，可以为 {@code null}
         */
        public Ask(String executionId, String owner, String toolName, String argsDigest, String argsText,
                   Origin origin) {
            this(executionId, owner, toolName, argsDigest, argsText, origin, null, false);
        }
    }

    /**
     * 一次决定的结果。
     *
     * @param verdict 结论的取值见 {@link ApprovalVerdict}
     * @param detail 给人看的一句话。空表示"没什么可补充的"
     */
    record Result(ApprovalVerdict verdict, String detail) {
    }

    /**
     * 列待批时的过滤条件。
     *
     * <p>三个条件都是"不填就不按它过滤"，而不是"填了空串就当空值"——后者会把"我没指定"
     * 与"我要找这一列为空的行"混成同一件事，而库里的 {@code chat_ref} 确实可能为空。
     *
     * @param owner 发起人，可以为 {@code null}
     * @param chatRef 通道内的地址（HTTP 是 {@code http:<chatId>}），可以为 {@code null}
     * @param sessionKey 会话键，可以为 {@code null}
     * @param limit 最多返回多少条；小于 1 按默认值，超过上限按上限
     */
    record PendingQuery(String owner, String chatRef, String sessionKey, int limit) {

        /** 一次最多列多少条：这是给人看的名单，不是导出。 */
        public static final int MAX_ITEMS = 200;

        /** 没指定条数时用这个。 */
        public static final int DEFAULT_ITEMS = 50;

        public PendingQuery {
            limit = limit < 1 ? DEFAULT_ITEMS : Math.min(limit, MAX_ITEMS);
            owner = blankToNull(owner);
            chatRef = blankToNull(chatRef);
            sessionKey = blankToNull(sessionKey);
        }

        /**
         * 不设任何条件的那一档：整张待批表按时间倒序。
         *
         * @return 查询
         */
        public static PendingQuery all() {
            return new PendingQuery(null, null, null, DEFAULT_ITEMS);
        }

        /**
         * 只按通道内的地址收窄：HTTP 里就是"这一段对话"。
         *
         * @param chatRef 通道内的地址
         * @return 查询
         */
        public static PendingQuery inChat(String chatRef) {
            return new PendingQuery(null, chatRef, null, DEFAULT_ITEMS);
        }

        private static String blankToNull(String value) {
            return value == null || value.isBlank() ? null : value;
        }
    }

    /**
     * 一条请求现在的样子（给接口与卡片渲染用）。
     *
     * @param id 审批编号
     * @param executionId 哪一轮发起的，可空
     * @param owner 发起人
     * @param toolName 工具名
     * @param argsSummary 参数摘要（已脱敏、已截断）
     * @param status 库里的状态
     * @param expired 是否已过期（按库的时钟判）
     * @param expiresAt 有效期
     * @param allowAlways 这条请求接不接受"以后都放行"
     */
    record Pending(String id, String executionId, String owner, String toolName, String argsSummary,
                   String status, boolean expired, Instant expiresAt, boolean allowAlways) {

        /**
         * 不接受"以后都放行"的那一档：除 exec 之外的审批都没有持久放行的落点。
         *
         * @param id 审批编号
         * @param executionId 哪一轮发起的，可空
         * @param owner 发起人
         * @param toolName 工具名
         * @param argsSummary 参数摘要
         * @param status 库里的状态
         * @param expired 是否已过期
         * @param expiresAt 有效期
         */
        public Pending(String id, String executionId, String owner, String toolName, String argsSummary,
                       String status, boolean expired, Instant expiresAt) {
            this(id, executionId, owner, toolName, argsSummary, status, expired, expiresAt, false);
        }
    }
}
