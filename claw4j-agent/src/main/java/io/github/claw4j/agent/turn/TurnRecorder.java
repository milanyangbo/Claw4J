package io.github.claw4j.agent.turn;

import io.github.claw4j.governance.audit.AuditErrorCode;
import io.github.claw4j.governance.audit.AuditEvent;
import io.github.claw4j.governance.audit.AuditStatus;
import io.github.claw4j.governance.audit.ToolCallAudit;
import io.github.claw4j.agent.channel.ConversationDelivery;
import io.github.claw4j.agent.channel.DeliveryTarget;
import io.github.claw4j.domain.NotifyPolicy;
import io.github.claw4j.domain.port.InboundMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;


/**
 * 一轮的记账与收尾：span 的属性、审计的两条事件、目标的额度、结果的投递。
 *
 * <p>从门面里抽出来，是因为这些事<b>与「怎么跑这一轮」无关</b>：它们只关心「跑完了、花了多少、
 * 成没成、要不要推出去」。留在门面里时，读一遍主路径要先跳过四十行 span 属性名。
 *
 * <p>四样东西都可能缺席（没开观测、没开审计、没开目标存储、没配推送），缺席时的行为统一是
 * <b>不做这件事</b>，不造空实现：造一个空实现会让「审计到底生效没有」没有答案。
 */
final class TurnRecorder {

    private static final Logger log = LoggerFactory.getLogger(TurnRecorder.class);

    /**
     * 审计规则层（ADR-0027）：这一轮开始与结束各一条事件。
     *
     * <p>为 null 时一行都不写。它不是可选优化——没开审计的部署本来就该零写入，造一个空实现去假装
     * 它在，会让「审计到底有没有生效」没有答案。
     */
    private final ToolCallAudit audit;

    /**
     * 结果投递与回收（A05）。可以为 null：没有 run 存储就没有「送到哪儿」这回事，那是能力不在场，
     * 同样不造空实现。
     */
    private final ConversationDelivery delivery;

    /**
     * @param audit 审计接缝，可以为 null
     * @param delivery 结果投递，可以为 null
     */
    TurnRecorder(ToolCallAudit audit, ConversationDelivery delivery) {
        this.audit = audit;
        this.delivery = delivery;
    }

    /**
     * 审计的「这一轮开始」。
     *
     * <p>与结束那条成对：只有结束的话，跑了多久、两条并发的先后都只能靠时间戳猜。
     *
     * @param scope 审计作用域
     */
    void runStarted(AuditEvent.Scope scope) {
        if (audit != null) {
            audit.runStarted(scope);
        }
    }

    /**
     * 收尾那条审计事件。没开审计时什么都不写——账本序号没有任何人需要。
     *
     * @param scope 审计作用域
     * @param status 这一轮的结局
     * @param errorCode 失败时的错误码，成功时为 null
     */
    void runFinished(AuditEvent.Scope scope, AuditStatus status, AuditErrorCode errorCode) {
        if (audit != null) {
            audit.runFinished(scope, status, errorCode);
        }
    }

    /**
     * 记下这一轮花掉的 token，按策略投递，然后写收尾那条审计（A04）。
     *
     * <p>这里只记模型轮，工具调用不归它记：这一层看不到工具循环里调了什么，猜一个填上去比留空更糟。
     * 工具调用那一项由 {@code MeteredToolCallback} 在调用发生的地方扣额度（A04），并在同一处落一行
     * 审计（P07）。要回答「这一轮调了哪些工具」，读 step 表里的 {@code StepKind#TOOL_CALLS} 行，
     * 不要读这里。
     *
     * <p>这一轮花掉的 token 不再记账（2026-11-25，ADR-0025 作废）：额度原本挂在目标上，而目标与
     * 会话语义层一起下线。现在这一层只负责收尾——脱敏后的回答落日志、按策略投递、写审计终态。
     * 要恢复用量统计，得在新的一层上重建，不是把 {@code tokens} 参数加回来。
     *
     * @param scope 审计作用域
     * @param answer 这一轮的回答全文
     * @param pushTo 要推的地址；null 表示不推
     * @param policy 通知策略
     */
    void closeTurn(AuditEvent.Scope scope, String answer,
                   DeliveryTarget pushTo, NotifyPolicy policy) {
        if (delivery != null && pushTo != null) {
            delivery.announce(pushTo, policy, answer);
        }
        runFinished(scope, AuditStatus.SUCCEEDED, null);
    }

    /**
     * 这一轮要不要推、推到哪儿。
     *
     * <p>同步请求（HTTP、飞书消息）的回答已经从响应里返回了，再推一次就是同一条内容出现两遍，
     * 那时返回 null。定时任务与审批续跑没有人等结果，于是推到这段对话（ADR-0027 决定四：结果只回到
     * 它开始的地方，不回退到「最近用过的通道」）。
     *
     * @param answeredAt 已经就地回答过的地址
     * @param message 入站消息，作为推送地址的来源
     * @return 要推的地址；不推时为 null
     */
    static DeliveryTarget pushTargetOf(DeliveryTarget answeredAt, InboundMessage message) {
        return answeredAt == null ? addressOf(message) : null;
    }

    /**
     * 这一轮来自哪段对话。没有通道名时是 null（老调用方与单测）。
     *
     * @param message 入站消息
     * @return 推送地址；通道名为空时为 null
     */
    static DeliveryTarget addressOf(InboundMessage message) {
        String channel = message.channel();
        if (channel == null || channel.isBlank()) {
            return null;
        }
        return new DeliveryTarget(channel, message.chatId(), message.direct());
    }

    
    /**
     * 这一轮花掉的 token。拿不到是 null，不是 0——不拿估算值冒充真实值（与
     * {@code MeteredChatModel} 同一个口径）。
     *
     * <p>两者必须分开：0 是「这一轮没花钱」，null 是「这一轮没有数」。目标记账拿 null 时不重算用量
     * （{@code JdbcSessionGoalStore#account}），拿 0 会把「没有数」记成「没花费」，而预算因此永远
     * 差一截，并且没有任何一处报错。
     *
     * @param response 模型响应，可为 null
     * @return 总 token 数；拿不到时为 null
     */
    static Long tokensOf(ChatResponse response) {
        if (response == null || response.getMetadata() == null || response.getMetadata().getUsage() == null) {
            return null;
        }
        Integer total = response.getMetadata().getUsage().getTotalTokens();
        return total == null ? null : total.longValue();
    }
}
