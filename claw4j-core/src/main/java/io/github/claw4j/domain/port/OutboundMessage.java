package io.github.claw4j.domain.port;

import java.util.Objects;

/**
 * 一条出站消息：Agent 算完之后交回通道的东西。
 *
 * @param chatId 回哪条会话，与 {@link InboundMessage#chatId()} 同源
 * @param text 要发出去的内容
 * @param finalChunk 最后一块，唯一的正常结束信号（见 {@link AgentPort#stream}）
 * @param executionId 这一轮的编号；答完即作废，只用于串日志与把几块认成一批
 */
public record OutboundMessage(String chatId, String text, boolean finalChunk, String executionId) {

    public OutboundMessage {
        Objects.requireNonNull(chatId, "chatId");
        Objects.requireNonNull(text, "text");
    }

    /**
     * 一条结束了的整块回答，不带轮次编号。
     *
     * @param text 要发出去的内容
     * @return 出站消息
     */
    public static OutboundMessage of(String chatId, String text) {
        return new OutboundMessage(chatId, text, true, null);
    }

    /**
     * 一条结束了的整块回答，带轮次编号。
     *
     * @param text 要发出去的内容
     * @param executionId 这一轮的编号，可以为 {@code null}
     * @return 出站消息
     */
    public static OutboundMessage of(String chatId, String text, String executionId) {
        return new OutboundMessage(chatId, text, true, executionId);
    }

    /**
     * 流式回答里的一块，不是结束信号。
     *
     * @param text 这一块的内容
     * @return 出站消息，{@code finalChunk} 为 false
     */
    public static OutboundMessage chunk(String chatId, String text) {
        return new OutboundMessage(chatId, text, false, null);
    }

    /**
     * 流式回答里的一块，带轮次编号。
     *
     * @param text 这一块的内容
     * @param executionId 这一轮的编号，可以为 {@code null}
     * @return 出站消息，{@code finalChunk} 为 false
     */
    public static OutboundMessage chunk(String chatId, String text, String executionId) {
        return new OutboundMessage(chatId, text, false, executionId);
    }
}
