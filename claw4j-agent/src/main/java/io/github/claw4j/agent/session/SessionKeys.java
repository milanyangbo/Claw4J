package io.github.claw4j.agent.session;

import io.github.claw4j.domain.SessionKeyFormat;
import io.github.claw4j.domain.principal.Principal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/**
 * 会话 id 的拼法。
 *
 * <p>{@link #ownerOf} 是归属键：现在是裸 {@code userId}（ADR-0030 下线了权限指纹）。run 的 owner、
 * 审计、定时任务的归属都用它，回答"这是谁的东西"。
 *
 * <p>{@code sessionIdOf} 是会话键：{@code claw4j:user:<owner>:<peer>}。2026-11-25 起它同时就是
 * 记忆 Advisor 的 sessionId（ADR-0026 修订）——不再有"段"这层后缀，所以"哪条对话"与"哪一段话"
 * 是同一个字符串。
 *
 * <p>曾经有过第三个成分"段"（第几世：跨天、空闲、{@code /new} 各换一个）。它解决的问题是
 * "一段对话怎么结束"；下线之后这件事没有了，代价是用户不再有"开新对话"的手段、上下文只能靠
 * 压缩控制——记在 ADR-0026 修订与 ADR-0029 修订里。
 *
 * <p>归属键与会话键仍然分开：同一个人在网页私聊里问到的数字，十分钟后在二十人的项目群里被念一次，
 * 就是一次没人复核的泄露。会话键里的 peer 段挡住这一层——它区分"哪个地址"，而 owner 只回答"谁"。
 *
 * <p>节点键的 peer 段由 {@code direct} 与两个 scope 决定（ADR-0029），判定在
 * {@link SessionScopeProperties}：私聊默认落 {@code main}（一个人的所有私聊算同一段），
 * 群聊默认按通道 + 群 id。形状与 OpenClaw 的 session key 同构
 * （{@code agent:<agentId>:<peer>}，{@code src/routing/session-key.ts:94}），
 * 对应它的 {@code session.dmScope: main} / {@code groupScope: per-group}
 * （{@code docs/concepts/session.md:158-166}）。
 *
 * <p>代价要认清：{@code dm-scope: main} 下一个人的所有私聊共用一个会话——网页里问到的数字，
 * 飞书私聊里的模型也看得见；这在一人一台机器上是便利，多人可及的部署里是串话。
 * 那一档必须显式配成 {@code per-channel-peer}，代价才是"同一个人换个通道要重讲一遍"。
 * 它把跨通道共享做成显式配置 {@code session.identityLinks}
 * （{@code docs/concepts/session.md:172-176}），本仓库把"共享"做成了默认、"隔离"做成配置。
 *
 * <p>权限指纹曾经在对话键里：记忆是把上一次的答案原样带进下一次提示词，而掺进指纹之后
 * "权限变了就是另一段会话"，降权前查出的数字因此不会被念出来。ADR-0030 把权限指纹整块
 * 下线（身份只剩 {@code userId}），这条保护也随之消失——<b>降权不重置会话</b>是它明码标价的
 * 代价（ADR 代价第 3 条）。第二步重建细粒度权限时，得同时想清楚"记忆里的旧数字怎么办"。
 *
 * <p>前缀不是装饰：会话表里还可能存别的命名空间（按工具、按技能），裸 id 进去就分不清了。
 */
public final class SessionKeys {

    /**
     * 会话 id 的命名空间。换会话维度时改这里加后缀，不要在这里去掉通道与会话 id。
     *
     * <p>字面量放在 {@link SessionKeyFormat}（ADR-0057）：HTTP 通道要反向还原这个键，而它不依赖
     * agent 模块。这里只是引用，不是第二份定义。
     */
    public static final String PREFIX = SessionKeyFormat.USER_PREFIX;

    /** 通道与 chatId 之间的分隔，以及缺 chatId 时的占位。 */
    static final String SESSION_SEPARATOR = ":";

    /**
     * 主会话占的 peer 段（ADR-0029）。
     *
     * <p>{@code dm-scope: main} 时所有私聊都拼这一段，于是"一个人的所有私聊算同一段"
     * 由键本身表达，而不是靠一张额外的映射表。
     */
    public static final String MAIN_PEER = "main";

    /** 没有 chatId 的通道（脚本、内部调用）落在这里：同一通道内共享，跨通道不共享。 */
    static final String NO_CHAT = "-";

    /**
     * 自带会话身份的地址前缀：定时任务。
     *
     * <p>它存在的原因是 {@code dmScope} 只该管「谁的私聊」——人跟人在哪儿说话。定时任务不是
     * 谁的私聊，把它并进 {@code main} 会让两次触发落进同一个主会话，还会把任务的目标挂到
     * 用户的主会话节点上。OpenClaw 也是按键形认这一类（{@code resolveEventSessionKey}，
     * {@code src/routing/session-key.ts}），不由"哪个字段为空"推断。
     */
    public static final String CRON_PREFIX = SessionKeyFormat.CRON_PREFIX;

    /**
     * 这个地址是不是自带会话身份（定时任务）的那一类。
     *
     * @param addr 通道里的地址，可以为 null
     * @return 是则真，{@code dmScope} 不作用于它
     */
    public static boolean isSelfAddressed(String addr) {
        return addr != null && addr.startsWith(CRON_PREFIX);
    }

    private SessionKeys() {
    }

    /**
     * 归属键：就是 {@code userId}。会话表的 {@code user_id} 列、run 的归属、审计、
     * 定时任务都认它，召回不认——召回按会话查（见 {@link RecallSessionTool}）。
     *
     * <p>它曾经是 {@code userId@权限指纹}：权限变了就换一把键，于是"降权之后什么都想不起来"。
     * 那个机制随权限指纹在 ADR-0030 里一起下线——身份现在只有一个字段，没有第二种"权限版本"
     * 可掺。代价是<b>降权不重置会话</b>（ADR 代价第 3 条）：历史里高权限时读到的内容还在上下文里。
     * 第二步重建细粒度权限时，这一条要跟着一起解决。
     *
     * @param principal 当前身份，不能为 null
     * @return 归属键
     * @throws IllegalArgumentException userId 为空时。空的后果不是"存不下"，
     *                                  而是所有人共用一个会话——它看起来是记得住的，
     *                                  只是记得是别人的
     */
    public static String ownerOf(Principal principal) {
        Objects.requireNonNull(principal, "principal");
        String userId = principal.userId();
        if (userId == null || userId.isBlank()) {
            throw new IllegalArgumentException(
                    "Principal.userId 不能为空：会话 id 由它派生，空了等于所有人共享一个会话");
        }
        return userId;
    }

    /**
     * 对话键：{@code claw4j:user:<owner>:<通道>:<chatId>}。
     *
     * <p>拆出 {@link #ownerOf} 是为了让调用方只算一次：一轮请求里会话 id 与
     * {@code user_id} 都要用，各算一遍的话，口径一改就可能只改到一半——
     * 表现是"记得住，但召回查不到"。
     *
     * @param owner   必须来自 {@link #ownerOf}，不要自己拼 {@code userId@x}
     * @param channel 这条消息从哪来（{@code InboundMessage#channel()}）
     * @param chatId  这一段对话在通道里的地址（{@code InboundMessage#chatId()}）；
     *                为空时落到 {@link #NO_CHAT}，表示"这条通道上不区分会话"
     * @return 不带段的对话键
     */
    public static String sessionIdOf(String owner, String channel, String chatId) {
        Objects.requireNonNull(owner, "owner");
        return PREFIX + owner
                + SESSION_SEPARATOR + orPlaceholder(channel)
                + SESSION_SEPARATOR + orPlaceholder(chatId);
    }

    /**
     * 会话节点键：{@code claw4j:user:<owner>:<peer 段>}，不含段（票 06、ADR-0029）。
     *
     * <p>peer 段由 {@code direct} 与两个 scope 决定：私聊默认落到 {@link #MAIN_PEER}，
     * 群聊默认按通道 + 群 id。同一个人的私聊与他在群里的发言因此是两个节点——这一条是硬要求，
     * 不区分的话群里的上下文会并进私聊，那是一处静默的越权读。
     *
     * <p>2026-11-25 起它就是会话 id 本身（ADR-0026 修订）：没有段，也没有挂在它上面的目标行。
     * 进度卡与意图仍按这个键存，所以它必须对同一段对话稳定。
     *
     * @param owner   归属键，来自 {@link #ownerOf}
     * @param direct  是不是私聊，来自 {@code InboundMessage#direct()}
     * @param channel 通道，可以为 null
     * @param chatId  通道里的地址，可以为 null
     * @param scopes  两个 scope 的生效值，见 {@link SessionScopeProperties}
     * @return 不含段的会话节点键
     */
    public static String conversationKeyOf(String owner, boolean direct, String channel, String chatId,
                                           SessionScopeProperties scopes) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(scopes, "scopes");
        String normalizedChannel = orPlaceholder(channel);
        String normalizedChat = orPlaceholder(chatId);
        String peer = direct
                ? scopes.directPeerOf(normalizedChannel, normalizedChat)
                : scopes.groupPeerOf(normalizedChannel, normalizedChat);
        return PREFIX + owner + SESSION_SEPARATOR + peer;
    }

    /**
     * 会话节点键的旧形状：{@code claw4j:user:<owner>:<通道>:<chatId>}。
     *
     * <p>只给两类地方：召回的身份校验（{@link SessionRecallScope#belongsTo} 用前缀判归属），
     * 以及审批续跑时拿到的那个已经算好的键。新代码按
     * {@link #conversationKeyOf(String, boolean, String, String, SessionScopeProperties)} 走。
     *
     * @param owner   归属键，来自 {@link #ownerOf}
     * @param channel 通道，可以为 null
     * @param chatId  通道里的地址，可以为 null
     * @return 不含段的会话节点键
     */
    public static String conversationKeyOf(String owner, String channel, String chatId) {
        return sessionIdOf(owner, channel, chatId);
    }

    /**
     * 便捷入口：一轮请求里 owner 与 sessionId 都要算，指纹只算一次。
     *
     * @param principal 当前身份
     * @param channel   通道，可以为 null
     * @param chatId    通道里的地址，可以为 null
     * @return 不带段的对话键
     */
    public static String sessionIdOf(Principal principal, String channel, String chatId) {
        return sessionIdOf(ownerOf(principal), channel, chatId);
    }

    /**
     * 通道会话的 id：{@code conv_<sha256 前 32 位>}（ADR-0029）。
     *
     * <p>由 (通道, 账号, 类型, 对端, 父会话, 线程) 派生，不是随机 uuid：同一条通道会话在任何时候
     * 算出来的都是同一个 id，于是登记它是一条幂等的 upsert，不需要"先查有没有"。形状照 OpenClaw 的
     * {@code buildConversationRef}（{@code src/routing/conversation-ref.ts}）——
     * {@code conv_} + {@code sha256(JSON.stringify([...]))} 的前 32 位。
     *
     * <p>本仓库没有 account 与 thread 这两维，恒用 {@code "default"} 与空串，与它
     * {@code accountId ?? "default"} 的口径一致：位置留着，将来加维度时 id 才不用重算。
     *
     * @param channel 通道名，可以为 null（落占位）
     * @param kind    三档之一：{@code direct} / {@code group} / {@code channel}
     * @param peerId  对端：私聊是用户，群聊是群
     * @return 这条通道会话的 id
     */
    public static String conversationRefOf(String channel, String kind, String peerId) {
        String canonical = "[" + jsonString(orPlaceholder(channel))
                + "," + jsonString(DEFAULT_ACCOUNT)
                + "," + jsonString(kind)
                + "," + jsonString(orPlaceholder(peerId))
                + ",\"\",\"\"]";
        return "conv_" + sha256Hex(canonical).substring(0, 32);
    }

    /** 没有 account 维时的固定值，与它 {@code accountId ?? "default"} 同口径。 */
    static final String DEFAULT_ACCOUNT = "default";

    /** 一个 JSON 字符串字面量。手工拼为了让哈希输入的字节与它 {@code JSON.stringify} 完全一致。 */
    private static String jsonString(String value) {
        StringBuilder out = new StringBuilder(value.length() + 2).append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    }
                    else {
                        out.append(c);
                    }
                }
            }
        }
        return out.append('"').toString();
    }

    private static String sha256Hex(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        }
        catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 不在 JRE 里，会话 id 无法派生", impossible);
        }
    }

    private static String orPlaceholder(String part) {
        return part == null || part.isBlank() ? NO_CHAT : part.trim();
    }

    /**
     * 缺省落占位。给 {@code ConversationLane} 用：它要拿同样规整过的
     * 三样去查指针、拼锁键，两边对 null 与空串的处理必须一致——否则 sessionId 里的 {@code "-"}
     * 与指针行里的 {@code ""} 会是同一条对话的两个身份，而锁键上差一个字符就是两把不同的锁。
     *
     * @param part 通道或 chatId，可以为 null
     * @return 规整后的值，空则落到 {@link #NO_CHAT}
     */
    public static String placeholder(String part) {
        return orPlaceholder(part);
    }
}
