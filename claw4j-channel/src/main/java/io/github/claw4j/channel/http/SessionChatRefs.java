package io.github.claw4j.channel.http;

import io.github.claw4j.domain.SessionKeyFormat;

/**
 * 从会话 id 里还原"这段话该发到哪"。
 *
 * <p>页面要"点一条历史会话就接着聊"，就得知道往哪个 {@code X-Claw4j-Chat-Id} 发。这个值藏在
 * 会话 id 里：
 *
 * <pre>
 *   claw4j:user:d3:http:http:see2
 *                └owner┘ └channel┘└chatRef┘
 * </pre>
 *
 * <p>{@code chatRef} 是 {@link HttpPrincipalResolver#chatId(String, String)} 拼的
 * {@code "http:" + 请求头里的值}，所以请求头要传的是 {@code see2}（去掉那一层）。
 *
 * <p><b>为什么不在页面里拆这个串：</b>那等于把"键怎么拼"抄成两份。{@code dm-scope}、通道名、
 * 前缀任何一处改了，页面上都不会报错——它只会把一段话发到一个新键上，聊出一段新会话。
 * 这里拆、坏掉就是 null，页面据此把输入框关掉，人看得见。
 *
 * <p><b>null 不是异常</b>，它表示"这条会话没有可续聊的地址"，有三种正常来源：
 * {@code dm-scope: main} 时 peer 段就是 {@code main}（一个人的所有私聊本就是同一段）、
 * 非 HTTP 通道（飞书、企微）的会话、以及定时任务。这些在页面上只能看，不能接着聊。
 */
final class SessionChatRefs {

    /** 这个页面所在的通道名。别处没有这个页面，所以写死在这里而不是读配置。 */
    static final String CHANNEL = "http";

    /** {@code chatRef} 的前缀，与 {@link HttpPrincipalResolver#chatId(String, String)} 成对。 */
    static final String CHAT_REF_PREFIX = CHANNEL + ":";

    private SessionChatRefs() {
    }

    /**
     * 会话 id 对应的请求头取值。
     *
     * @param sessionId 会话 id（{@code claw4j:user:<owner>:<peer>}）
     * @param owner 归属键；用它剥前缀而不按冒号切——owner 里可能有冒号
     * @return 请求头该传的值；这条会话不能续聊时为 null
     */
    static String chatIdOf(String sessionId, String owner) {
        if (sessionId == null || owner == null || owner.isEmpty()) {
            return null;
        }
        String prefix = SessionKeyFormat.USER_PREFIX + owner + ":";
        if (!sessionId.startsWith(prefix)) {
            return null;
        }
        String peer = sessionId.substring(prefix.length());
        int colon = peer.indexOf(':');
        if (colon <= 0) {
            // 没有通道段：main 聚合会话、没有 chatId 的通道。
            return null;
        }
        if (!CHANNEL.equals(peer.substring(0, colon))) {
            return null;
        }
        String chatRef = peer.substring(colon + 1);
        if (!chatRef.startsWith(CHAT_REF_PREFIX)) {
            // chatRef 不从 http: 起，说明这条不是本通道写进去的形状。宁可只读，也不发到猜出来的地方。
            return null;
        }
        String chatId = chatRef.substring(CHAT_REF_PREFIX.length());
        return chatId.isEmpty() ? null : chatId;
    }
}
