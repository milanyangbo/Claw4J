package io.github.claw4j.agent.session;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

import org.springframework.ai.session.Session;

/**
 * 会话 metadata 里那几个我们自己用的键。
 *
 * <p>为什么放在 metadata 而不是另开一张表：框架的 {@code Session} 本来就是"id + 建的时间 +
 * 一张给调用方的 map"，归属（{@link SessionMemoryConfiguration#OWNER_ATTRIBUTE}）就存在这里，
 * 这是它的设计用途。另开一张表等于给同一份会话身份造第二处存放点，两处对不上时没人知道该信谁。
 *
 * <p>{@code SessionRepository#save} 的契约写明是"Persists session metadata (create or update)"、
 * "other metadata fields are replaced"——所以改一个键必须带上整份 metadata 一起写，
 * 少了 owner 这条会话就从所有人的列表里消失了。{@link #withTitle} 负责这件事。
 */
public final class SessionMetadata {

    /**
     * 用户自己起的显示名。
     *
     * <p>没有这一格时，标题由首条用户消息派生（{@code JdbcSessionQuery#titleOf}）。
     * 两者是"覆盖"关系，不是"合并"：改过名之后，再说什么都不影响那个名字。
     */
    public static final String TITLE_ATTRIBUTE = "claw4j.title";

    private SessionMetadata() {
    }

    /**
     * 这条会话属于谁。
     *
     * <p>取不到就是空串：那种行不属于任何人，列表与逐轮都不该认。
     *
     * @param session 框架那一行
     * @return 归属键；没有这一格时是空串
     */
    public static String ownerOf(Session session) {
        Object owner = session.metadata() == null ? null : session.metadata().get(
                SessionMemoryConfiguration.OWNER_ATTRIBUTE);
        return owner == null ? "" : owner.toString();
    }

    /**
     * 用户起的名字。
     *
     * @param session 框架那一行
     * @return 名字；没改过名或者存在空白时是 null（调用方回落到派生标题）
     */
    public static String titleOf(Session session) {
        Object title = session.metadata() == null ? null : session.metadata().get(TITLE_ATTRIBUTE);
        if (title == null) {
            return null;
        }
        String text = title.toString().trim();
        return text.isEmpty() ? null : text;
    }

    /**
     * 同一份 metadata 换一个标题。
     *
     * <p>整份带上，不是只放标题：{@code save} 会替换掉其余字段（见类注释）。
     *
     * @param session 原来那一行
     * @param title 新标题
     * @return 新的一份，可以直接交给 {@code save}
     */
    public static Map<String, Object> withTitle(Session session, String title) {
        Objects.requireNonNull(session, "session");
        Map<String, Object> merged = new LinkedHashMap<>(
                session.metadata() == null ? Map.of() : session.metadata());
        merged.put(TITLE_ATTRIBUTE, title);
        return merged;
    }
}
