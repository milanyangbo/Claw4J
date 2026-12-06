package io.github.claw4j.domain.inbound;

import java.time.Instant;
import java.util.Objects;

/**
 * 一条待处理（已落库）的入站事件：{@link InboundEvent} 的五个字段，加上"它在哪个队列"。
 *
 * <p>整条落成一列 JSON，不拆成列（见 {@code V1__schema.sql} 的注释）：拆了之后每加一个字段
 * 就是一次迁移，而队列表从来不按内容查询——只按 id、状态、车道、时间。这一层也不读里面的
 * 内容，它只是把同一个值原样取回来。
 *
 * @param queueName 队列名，就是通道名（{@code feishu} / {@code slack} …）；主键的一半
 * @param eventId 平台侧的事件标识（重推时不变的那个）
 * @param conversationId 回哪条会话；同时也是串行车道的键
 * @param senderId 发消息的人，认人用
 * @param text 用户说的话
 * @param receivedAt 平台侧收到的时间，顺序由它给（同毫秒再按 {@code eventId}）
 * @param direct 是不是私聊；要落库：重启后原始事件不在了，丢了会把群消息当私聊
 */
public record QueuedInbound(String queueName,
                            String eventId,
                            String conversationId,
                            String senderId,
                            String text,
                            Instant receivedAt,
                            boolean direct) {

    /**
     * 不带 direct 的构造：算私聊。
     *
     * <p>给不会收到群消息的通道与单测用。会收到群的通道必须走七参那个。
     */
    public QueuedInbound(String queueName, String eventId, String conversationId,
                         String senderId, String text, Instant receivedAt) {
        this(queueName, eventId, conversationId, senderId, text, receivedAt, true);
    }

    public QueuedInbound {
        Objects.requireNonNull(queueName, "queueName");
        Objects.requireNonNull(eventId, "eventId");
        Objects.requireNonNull(conversationId, "conversationId");
        Objects.requireNonNull(receivedAt, "receivedAt");
    }

    /** 串行车道：同一条会话上同时只有一条在跑。 */
    public String laneKey() {
        return conversationId;
    }
}
