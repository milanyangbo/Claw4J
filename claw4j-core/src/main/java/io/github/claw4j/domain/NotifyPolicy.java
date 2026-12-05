package io.github.claw4j.domain;

/**
 * 一件事的通知策略：结果出来之后要不要主动去找人（ADR-0018）。
 *
 * <p>策略是这一轮的属性，不是通道的属性。同一个人可以在飞书里盯着一件事、同时让另一件定时跑；
 * "吵不吵人"取决于那件事是怎么起头的，而不是它是从哪个通道问出来的。
 *
 * <p>三档，各对应一个真实的场景：
 * <ul>
 *   <li>{@link #DONE_ONLY}：做完了说一次。交互式提问的默认。</li>
 *   <li>{@link #SILENT}：一次都不说，结果等人来查。定时任务用它（P05）——到点自己醒来跑一趟的
 *       事，每跑一趟就推一条消息，等于把"自动化"做成"骚扰"；而"结果查不到"是另一回事：
 *       结果仍然落在那段对话与审计里，只是没有人被通知。</li>
 *   <li>{@link #STATE_CHANGES}：每次状态变化都说一句。等审批（P02）与长时间委派要它——
 *       那种场景下"什么都没发生"和"正在等"看起来一模一样。</li>
 * </ul>
 *
 * <p>{@link #SILENT} 不等于"结果丢了"：三档都不影响结果落库，只影响要不要主动推。这是本条与
 * "结果投递"分开的原因——推是找人，存是记账，两者失败姿势完全不同（推失败记一条日志，
 * 存失败是审计少一行）。
 */
public enum NotifyPolicy {

    DONE_ONLY("done_only"),
    SILENT("silent"),
    STATE_CHANGES("state_changes");

    /** 没指定策略的调用方走这一档：交互式提问的默认。 */
    public static final NotifyPolicy DEFAULT = DONE_ONLY;

    private final String column;

    NotifyPolicy(String column) {
        this.column = column;
    }

    /** 落库的写法，与基线 {@code V1__schema.sql} 里 {@code ck_agent_schedule_notify_policy} 逐字对应。 */
    public String column() {
        return column;
    }

    /** 终态（做完、失败、额度用尽）时要不要推一次。 */
    public boolean announcesFinish() {
        return this != SILENT;
    }

    /**
     * 回读时把列值翻回枚举。
     *
     * @param column 库里存的列值
     * @return 对应的策略
     * @throws IllegalArgumentException 库里出现了枚举不认识的值。宁可抛也不返回默认值：
     *                                  把"不吵人"读成"吵人"只是烦一次，反过来会把一件说好了
     *                                  不打扰的事变成每次都推
     */
    public static NotifyPolicy fromColumn(String column) {
        for (NotifyPolicy policy : values()) {
            if (policy.column.equals(column)) {
                return policy;
            }
        }
        throw new IllegalArgumentException("未知的通知策略：" + column);
    }
}
