package io.github.claw4j.agent.session;

import io.github.claw4j.domain.ContextKeys;
import io.github.claw4j.domain.port.SessionQuery;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.session.EventFilter;
import org.springframework.ai.session.Session;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.SessionService;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 侧边栏读侧的 JDBC 实现（票 02）：只读框架那两张表，不新增存储。
 *
 * <p>两个方法各走框架的一个读入口，见 {@link SessionQuery}：{@link #list} 走
 * {@code findByMetadata}（2.1 没有 {@code user_id} 列，归属在 metadata 索引里；有哪些会话），
 * {@link #conversation} 走 {@code getEvents}（这条会话里每一轮）。
 *
 * <p>归属判定在 {@link #conversation} 里做，不在 SQL 里：框架的 {@code findById} 不带 owner，
 * 于是"这个 id 存不存在"与"是不是你的"必须在这一层合成一个答案——不属于就当作不存在，
 * 不泄露"存在但不是你的"。
 *
 * <p>{@link #list} 只收 {@code claw4j:user:} 开头的 id：定时任务（{@code cron:<taskId>}）与子 Agent
 * 也算会话，但它们不是"这个人在跟谁说话"，混进侧边栏之后，一个人的列表里会出现几条他从未
 * 打开过的对话，而且标题是从定时任务的提示词里截的。
 */
public final class JdbcSessionQuery implements SessionQuery {

    /** 侧边栏一行只看两格：`#` 之类开头的记号，与压平之后的空白。 */
    private static final Pattern MARKDOWN_MARKERS = Pattern.compile("(?m)^\\s{0,3}(?:```[\\w-]*|[#>\\-*+]{1,3})\\s*");

    /** 标题最长多少个字符（按码点算，不切坏表情）。 */
    private static final int TITLE_LIMIT = 40;

    /**
     * 知识库那层拼出来的合成文本的记号：第一行、问题前缀、结尾。
     *
     * <p>只用来读本票之前落库的那些（正文与 metadata 里都没有原话）。不引用那层自己的模板常量
     * ——本模块不依赖它，而且判据是"结构"不是"用了哪一版用法"，模板里的「用法」换成什么都一样切。
     */
    private static final String KNOWLEDGE_SHELL_HEAD = "下面是从内部知识库里检索到的资料";
    private static final String KNOWLEDGE_SHELL_RULE = "---------------------";
    private static final String KNOWLEDGE_SHELL_QUESTION = "\n\n问题：";
    private static final String KNOWLEDGE_SHELL_ANSWER = "\n\n回答：";

    /** 逐轮只回这两类：{@code system}、工具请求与工具结果不是"说过的话"。 */
    private static final Set<MessageType> TURNS = Set.of(MessageType.USER, MessageType.ASSISTANT);

    /** 列表排序：最后活动倒序，同一时刻按 id 倒序——游标要在同一时刻上仍能定序。 */
    private static final Comparator<SessionQuery.Summary> NEWEST_FIRST =
            Comparator.comparing(SessionQuery.Summary::lastActivityAt)
                    .thenComparing(SessionQuery.Summary::id)
                    .reversed();

    private final SessionService sessions;

    /**
     * 会话服务，读的是它背后那两张表
     */
    public JdbcSessionQuery(SessionService sessions) {
        this.sessions = Objects.requireNonNull(sessions, "sessions");
    }

    @Override
    public SessionQuery.Page list(String owner, int limit, String cursor) {
        Objects.requireNonNull(owner, "owner");
        int size = clamp(limit);
        Cursor after = Cursor.parse(cursor);

        List<SessionQuery.Summary> rows =
                new ArrayList<>(sessions.findByMetadata(SessionMemoryConfiguration.OWNER_ATTRIBUTE, owner)
                        .stream()
                .filter(session -> session.id().startsWith(SessionKeys.PREFIX))
                .map(this::summarize)
                .toList());
        rows.sort(NEWEST_FIRST);

        int from = 0;
        while (after != null && from < rows.size() && after.covers(rows.get(from))) {
            from++;
        }
        int to = Math.min(from + size, rows.size());
        List<SessionQuery.Summary> page = List.copyOf(rows.subList(from, to));
        String next = (to < rows.size() && to > from) ? Cursor.keyOf(rows.get(to - 1)) : null;
        return new SessionQuery.Page(page, next);
    }

    @Override
    public Optional<SessionQuery.Conversation> conversation(String owner, String sessionId, int limit) {
        Objects.requireNonNull(owner, "owner");
        Objects.requireNonNull(sessionId, "sessionId");
        Session session = sessions.findById(sessionId);
        if (session == null || !owner.equals(ownerOf(session))) {
            return Optional.empty();
        }
        int size = clamp(limit);
        // lastN 而不是分页：打开会话要看的是"最近说了什么"，而分页从最早一条开始——
        // 一段聊了三个月的会话，第一页永远是三个月前那几句。窗口会按轮补齐（框架契约），
        // 所以回条数可能比 limit 多，这是有意的：半轮比少一条更难解释。
        List<SessionEvent> window = sessions.getEvents(sessionId, EventFilter.builder()
                .messageTypes(TURNS)
                .excludeSynthetic(true)
                .lastN(size)
                .build());
        boolean hasMore = !window.isEmpty() && !window.getFirst().getId().equals(firstEventId(sessionId));
        List<SessionQuery.Turn> turns = window.stream().map(JdbcSessionQuery::turnOf).toList();
        return Optional.of(new SessionQuery.Conversation(sessionId, session.createdAt(), turns, hasMore));
    }

        /** 侧边栏一行：id、建的时候、最后活动、标题。 */
    private SessionQuery.Summary summarize(Session session) {
        List<SessionEvent> tail = sessions.getEvents(session.id(), EventFilter.lastN(1));
        Instant lastActivityAt = tail.isEmpty() ? session.createdAt() : tail.getLast().getTimestamp();
        // 改过名就用那个名字，并且不再去查首条消息——标题是"给人认的"，
        // 人已经认过一次了，没有理由每翻一页都重算一遍。
        String named = SessionMetadata.titleOf(session);
        String title = named != null ? named : titleOf(firstUserText(session.id()));
        return new SessionQuery.Summary(session.id(), session.createdAt(), lastActivityAt, title);
    }

    /**
     * 首条用户消息：{@code messageTypes(USER)} 里最早的那条。
     *
     * <p>2.1 的 {@code EventFilter} 不再有 {@code page/pageSize}，读入口只给窗口（最近 N 条）。
     * 这里要的是最早一条，所以取全量再取第一个——代价与 {@code page(0).pageSize(1)} 时相同：
     * 框架那条 SQL 本来就是升序取回全部事件、再在内存里切片，并没有把 limit 下推到库里。
     *
     * <p>不看压缩边界：压缩归档的照样读得到，否则聊长了之后侧边栏的标题
     * 会突然变成"新对话"——归档的是上下文窗口，不是这段对话叫什么。
     * @return 正文；没有用户消息时为 null
     */
    private String firstUserText(String sessionId) {
        List<SessionEvent> first = sessions.getEvents(sessionId, EventFilter.builder()
                .messageTypes(Set.of(MessageType.USER))
                .excludeSynthetic(true)
                .build());
        return first.isEmpty() ? null : visibleUserText(first.getFirst());
    }

        /** 这条会话最早一条事件的编号，用来判"后面还有没有更早的"。 */
    private String firstEventId(String sessionId) {
        List<SessionEvent> first = sessions.getEvents(sessionId, EventFilter.all());
        return first.isEmpty() ? null : first.getFirst().getId();
    }

    /**
     * 这条会话的归属键。
     *
     * <p>2.1 起归属不在会话行上，在 metadata 里（键见
     * {@link SessionMemoryConfiguration#OWNER_ATTRIBUTE}）。判它在 {@link SessionMetadata}，
     * 写入口（{@link JdbcSessionAdmin}）用的是同一份判据——两处各写一遍，
     * 改一处就有一条路认错人。
     * @return 归属键；没有这一格时是空串
     */
    private static String ownerOf(Session session) {
        return SessionMetadata.ownerOf(session);
    }

    /**
     * 这一轮用户真正说的那句。
     *
     * <p>知识库那层在记忆那层外层，落库的是它改写后的整段（头 + 检索到的资料 + {@code 问题：} + 原话）。
     * 那一份必须原样留着——框架靠"库里最后 k 条 = 本次请求的前 k 条"认前缀。所以原话另存一份
     * 在消息 metadata 上（键 {@link ContextKeys#USER_TEXT}），这里优先取它。
     *
     * <p>没有这份 metadata 的是本票之前落的那些，按外壳切一次；
     * 判据三条（开头是外壳第一行、结尾是 {@code 回答：}、资料段有两条分隔线）缺一条就原样返回,
     * 宁可露出外壳，也不切掉用户的话。
     *
     * @param event 一条消息事件
     * @return 显示用的正文
     */
    static String visibleUserText(SessionEvent event) {
        if (event.getMessageType() != MessageType.USER) {
            return event.getMessage().getText();
        }
        Object recorded = event.getMessage().getMetadata().get(ContextKeys.USER_TEXT);
        if (recorded instanceof String text && !text.isBlank()) {
            return text;
        }
        return unwrapKnowledgeShell(event.getMessage().getText());
    }

    /**
     * 从知识库那层的合成文本里取回原话。
     *
     * @param text 落库的正文，可以为 null
     * @return 原话；不是合成文本时原样返回
     */
    static String unwrapKnowledgeShell(String text) {
        if (text == null || !text.startsWith(KNOWLEDGE_SHELL_HEAD)) {
            return text;
        }
        String trimmed = text.stripTrailing();
        if (!trimmed.endsWith(KNOWLEDGE_SHELL_ANSWER)) {
            return text;
        }
        // 资料段夹在两条分隔线之间。问题前缀只能取第二条分隔线之后的第一个：
        // 取最后一个会切到用户原话里的「问题：」（它自己也是合法的正文）。
        int firstRule = trimmed.indexOf(KNOWLEDGE_SHELL_RULE);
        if (firstRule < 0) {
            return text;
        }
        int secondRule = trimmed.indexOf(KNOWLEDGE_SHELL_RULE, firstRule + KNOWLEDGE_SHELL_RULE.length());
        if (secondRule < 0) {
            return text;
        }
        int ask = trimmed.indexOf(KNOWLEDGE_SHELL_QUESTION, secondRule + KNOWLEDGE_SHELL_RULE.length());
        if (ask < 0) {
            return text;
        }
        int from = ask + KNOWLEDGE_SHELL_QUESTION.length();
        int to = trimmed.length() - KNOWLEDGE_SHELL_ANSWER.length();
        if (to <= from) {
            return text;
        }
        String own = trimmed.substring(from, to).strip();
        return own.isEmpty() ? text : own;
    }

    /**
     * 一条事件 → 一轮。
     * @return 一轮
     */
    private static SessionQuery.Turn turnOf(SessionEvent event) {
        return new SessionQuery.Turn(event.getId(), event.getTimestamp(),
                event.getMessageType().name().toLowerCase(Locale.ROOT), visibleUserText(event));
    }

    /**
     * 标题：压平空白、去掉开头的 Markdown 记号、截断 40 字。
     *
     * @param raw 首条用户消息的正文，可以为 null
     * @return 显示名；没有正文时是 {@link SessionQuery#UNTITLED}
     */
    static String titleOf(String raw) {
        if (raw == null || raw.isBlank()) {
            return SessionQuery.UNTITLED;
        }
        String text = MARKDOWN_MARKERS.matcher(raw).replaceAll("").replaceAll("\\s+", " ").trim();
        if (text.isEmpty()) {
            return SessionQuery.UNTITLED;
        }
        if (text.codePointCount(0, text.length()) <= TITLE_LIMIT) {
            return text;
        }
        return text.substring(0, text.offsetByCodePoints(0, TITLE_LIMIT)) + "…";
    }

    /**
     * 每页条数的上限与下限。
     * @return 1..{@link SessionQuery#MAX_LIMIT}
     */
    private static int clamp(int limit) {
        return Math.min(Math.max(limit, 1), SessionQuery.MAX_LIMIT);
    }

    /**
     * 翻页游标：{@code <最后活动毫秒>:<会话 id>}。
     *
     * <p>不用下标：列表按最后活动排序，聊一句就会重排，下标会把上一页的尾巴带到下一页。
     * 不用"只给 id"：那要去查 id 才能知道从哪开始，而这一页的排序键本来就在手里。
     *
     * <p>会话 id 里本来就有冒号（{@code claw4j:user:...}），所以按<b>第一个</b>冒号切：
     * 毫秒数里没有冒号，这样切永远不含糊。
     *
     */
    private record Cursor(Instant at, String id) {

        static String keyOf(SessionQuery.Summary summary) {
            return summary.lastActivityAt().toEpochMilli() + ":" + summary.id();
        }

        /**
         * @param cursor 上一页的 {@code nextCursor}，可以为 null（第一页）
         * @return 游标；null 表示第一页
         * @throws IllegalArgumentException 形状不认识——那是调用方把别的东西传进来了
         */
        static Cursor parse(String cursor) {
            if (cursor == null || cursor.isBlank()) {
                return null;
            }
            int split = cursor.indexOf(':');
            if (split <= 0 || split == cursor.length() - 1) {
                throw new IllegalArgumentException("cursor 必须是上一页返回的 nextCursor：" + cursor);
            }
            try {
                return new Cursor(Instant.ofEpochMilli(Long.parseLong(cursor.substring(0, split))),
                        cursor.substring(split + 1));
            }
            catch (NumberFormatException notACursor) {
                throw new IllegalArgumentException("cursor 必须是上一页返回的 nextCursor：" + cursor, notACursor);
            }
        }

        /**
         * 这一行是否已经翻过去了（在游标那一行之前或就是它）。
         * @return 是则真
         */
        boolean covers(SessionQuery.Summary row) {
            int byTime = row.lastActivityAt().compareTo(at);
            return byTime > 0 || (byTime == 0 && row.id().compareTo(id) >= 0);
        }
    }
}
