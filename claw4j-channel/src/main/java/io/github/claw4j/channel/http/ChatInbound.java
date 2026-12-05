package io.github.claw4j.channel.http;

import io.github.claw4j.domain.NotifyPolicy;
import io.github.claw4j.domain.port.InboundMessage;

import java.time.Instant;

/**
 * 把一次 HTTP 请求翻译成入站消息。两个入口共用：同步的 {@code /} 与 {@code /stream}，
 * 以及非阻塞的 {@code /send}。
 *
 * <p>抽出来是因为里面有两条**不能各写一遍**的判断：认人失败回 401 而不是 500，
 * 以及 {@code notifyPolicy} 拼错就 400、不静默退回默认（那个方向是该说的一次没说）。
 * 两处各写一份，迟早一处改了另一处没改，而症状是"同一个请求换条路径行为就变了"。
 */
final class ChatInbound {

    private ChatInbound() {
    }

    /**
     * 翻译。
     *
     * @param resolver 认人
     * @param request 请求体
     * @param user 请求头里的用户标识，可为 null（缺失即 401）
     * @param chatId 请求头里的会话标识，可为 null
     * @return 入站消息
     */
    static InboundMessage of(HttpPrincipalResolver resolver,
                             HttpChatController.AskRequest request,
                             String user,
                             String chatId) {
        if (request == null || request.text() == null || request.text().isBlank()) {
            throw new HttpChatController.InvalidRequestException("text 不能为空");
        }
        var principal = resolver.resolve(user);
        return new InboundMessage(
                principal,
                resolver.chatId(principal.userId(), chatId),
                request.text(),
                Instant.now(),
                null,
                HttpChatController.CHANNEL,
                notifyPolicyOf(request));
    }

    /**
     * 请求里点名的通知策略。
     *
     * <p>拼错就 400，不静默退回默认：{@code silent} 与 {@code done_only} 的差别是要不要去找人，
     * 静默退回的方向是该说的一次没说，而那种错事后表现为结果去哪了，
     * 没人会想到是请求里少写一个字母。
     */
    private static NotifyPolicy notifyPolicyOf(HttpChatController.AskRequest request) {
        String asked = request.notifyPolicy();
        if (asked == null || asked.isBlank()) {
            return NotifyPolicy.DEFAULT;
        }
        try {
            return NotifyPolicy.fromColumn(asked.strip());
        } catch (IllegalArgumentException unknown) {
            throw new HttpChatController.InvalidRequestException("未知的 notifyPolicy：" + asked.strip()
                    + "（可选 done_only / silent / state_changes）");
        }
    }
}
