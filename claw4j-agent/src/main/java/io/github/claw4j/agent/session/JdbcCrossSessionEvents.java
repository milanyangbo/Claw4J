package io.github.claw4j.agent.session;

import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.session.EventType;
import org.springframework.ai.session.SessionEvent;
import org.springframework.ai.session.support.SessionEventCodec;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.util.Assert;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 跨会话检索的 JDBC 实现：一条 SQL 查 {@code ai_session_event}（票 05）。
 *
 * <p>表名写全限定、走主连接池。会话仓储那一路不同：框架生成的 SQL 不带 schema，
 * 必须另开一个池把 {@code currentSchema} 指过去（见 {@link SessionSchema}）。这里的 SQL
 * 全在本类手里，加上前缀之后不依赖连接的 {@code search_path}，也就不需要第二个
 * {@code DataSource}——容器里出现两个会让 {@code @ConditionalOnSingleCandidate(DataSource.class)}
 * 那套自动配置整套不装配。
 *
 * <p>列清单与 2.1 的 {@code SELECT_EVENT_COLUMNS} 对齐：2.0 的 {@code message_data} 变成了
 * {@code payload}，并多了 {@code event_type}（{@code MESSAGE} / {@code COMPACTION}）。
 * 行映射照框架的 {@code SessionEventRowMapper}：解码交给 {@link SessionEventCodec}，
 * 不自己拼 {@code Message}——工具调用、附件、思考块各有各的装法，自己解只会解对文本那一类。
 *
 * <p>排序与分页照框架：{@code ORDER BY e.seq ASC} 再 {@code LIMIT ? OFFSET ?}，所以
 * {@code page=0} 拿到的是最早几条，不是最近几条。两侧顺序必须一致：同一个查询在两个范围下
 * 给出不同结果，那种差异只在翻旧账时才会被发现。
 *
 * <p>关键词一段照方言的 {@code getKeywordFilterFragment}：
 * {@code LOWER(COALESCE(e.message_content, '')) LIKE ? ESCAPE '!'}，参数是
 * {@code "%" + 转义过的 lower(词) + "%"}。不自己写大小写敏感的子串匹配——模型给的关键词是
 * 随手写的，正文里的写法不一定一样。
 */
public final class JdbcCrossSessionEvents implements CrossSessionEvents {

    /**
     * 列清单与 2.1 的 {@code SELECT_EVENT_COLUMNS} 一致：行映射靠这些名字取值。
     *
     * <p>表名是拼出来的（{@code %s} 来自 {@link SessionSchema#qualifier}）：schema 可配
     * （{@code claw4j.advisor.session.schema}），写死 {@code claw4j_session} 的话，改配之后这条 SQL
     * 会报 {@code BadSqlGrammarException}，而那一档的异常被降级成"没找到"。
     */
    private static final String SELECT = """
            SELECT e.id, e.session_id, e.timestamp, e.event_type, e.message_type, \
            e.message_content, e.payload, e.synthetic, e.metadata
            FROM %sai_session_event e WHERE 1 = 1""";

    /** 与 {@code JdbcSessionRepositoryDialect#getKeywordFilterFragment} 同形，但不带前缀的 {@code AND}。 */
    private static final String KEYWORD = "LOWER(COALESCE(e.message_content, '')) LIKE ? ESCAPE '!'";

    private static final SessionEventCodec CODEC = new SessionEventCodec();

    /**
     * 行 → 事件，照框架 {@code SessionEventRowMapper} 的步骤。
     *
     * <p>{@code synthetic} 只在为真时写进 metadata 一份：{@code SessionEvent#isSynthetic}
     * 读的就是这个键，不写的话整条消息都会被当成"用户说的"。
     */
    private static final RowMapper<SessionEvent> ROWS = (rs, rowNum) -> {
        String eventType = rs.getString("event_type");
        String messageType = rs.getString("message_type");
        SessionEvent.Builder builder = CODEC.decode(new SessionEventCodec.EncodedEvent(
                eventType == null ? EventType.MESSAGE : EventType.of(eventType),
                messageType == null ? null : MessageType.valueOf(messageType),
                rs.getString("message_content"), rs.getString("payload")));
        Map<String, Object> decoded = CODEC.fromJsonMap(rs.getString("metadata"));
        Map<String, Object> metadata = decoded == null ? new HashMap<>() : new HashMap<>(decoded);
        if (rs.getBoolean("synthetic")) {
            metadata.put(SessionEvent.METADATA_SYNTHETIC, true);
        }
        LocalDateTime at = rs.getObject("timestamp", LocalDateTime.class);
        return builder
                .id(rs.getString("id"))
                .sessionId(rs.getString("session_id"))
                .timestamp(at.toInstant(ZoneOffset.UTC))
                .metadata(metadata)
                .build();
    };

    private final JdbcTemplate jdbc;

    private final String select;

    /**
     * @param jdbc JDBC 句柄，走主连接池
     * @param schema 会话 schema 名，可空（空表示用 {@link SessionSchema} 的默认值）
     */
    public JdbcCrossSessionEvents(JdbcTemplate jdbc, String schema) {
        this.jdbc = jdbc;
        this.select = SELECT.formatted(SessionSchema.qualifier(schema));
    }

    @Override
    public List<SessionEvent> find(Search search) {
        Assert.notNull(search, "search");

        StringBuilder sql = new StringBuilder(select);
        List<Object> args = new ArrayList<>();
        // 摘要与钉住的提示词不是"我说过的话"，召回它们只是白占上下文。
        sql.append(" AND e.synthetic = false");
        if (search.since() != null) {
            sql.append(" AND e.timestamp >= ?");
            args.add(utc(search.since()));
        }
        if (!search.messageTypes().isEmpty()) {
            sql.append(" AND e.message_type IN (");
            List<String> marks = new ArrayList<>();
            search.messageTypes().forEach(type -> {
                marks.add("?");
                args.add(type.name());
            });
            sql.append(String.join(", ", marks)).append(')');
        }
        appendKeywords(sql, args, search);

        sql.append(" ORDER BY e.seq ASC");
        sql.append(" LIMIT ? OFFSET ?");
        args.add(search.pageSize());
        args.add((long) search.page() * search.pageSize());

        return jdbc.query(sql.toString(), args.toArray(), ROWS);
    }

    /**
     * 关键词：{@code any} 用 OR 连、{@code all} 用 AND 连，整体加一对括号。
     *
     * <p>不加括号会跟前后的 {@code AND} 粘错：{@code any} 模式下 {@code AND a OR b} 变成
     * "（全部条件 AND a）OR b"，b 一命中就无视 synthetic 与时间范围。
     */
    private static void appendKeywords(StringBuilder sql, List<Object> args, Search search) {
        List<String> keywords = search.keywords();
        if (keywords.isEmpty()) {
            return;
        }
        String glue = search.matchMode() == Search.MatchMode.ALL ? " AND " : " OR ";
        sql.append(" AND (");
        for (int i = 0; i < keywords.size(); i++) {
            if (i > 0) {
                sql.append(glue);
            }
            sql.append(KEYWORD);
            args.add(contains(keywords.get(i)));
        }
        sql.append(')');
    }

    /**
     * 一个词变成 LIKE 的模式：先转义 {@code !}（它是转义符本身），再转 {@code %} 与 {@code _}，
     * 两端各补一个通配符。顺序不能反——先转 {@code %} 的话，{@code !} 变 {@code !!} 时会把
     * 已补上的转义符再转一遍。
     */
    static String contains(String term) {
        String escaped = term.replace("!", "!!").replace("%", "!%").replace("_", "!_");
        return "%" + escaped.toLowerCase(Locale.ROOT) + "%";
    }

    /** 库里存的是 UTC 的 {@code LocalDateTime}，按 UTC 解释回去。 */
    private static LocalDateTime utc(Instant instant) {
        return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
    }
}
