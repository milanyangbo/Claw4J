package io.github.claw4j.agent.session;

import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.session.EventQuery;
import org.springframework.ai.session.SessionEvent;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * 跨全部会话检索事件，一趟查完整个库，不按会话收窄（票 05）。
 *
 * <p>框架的检索入口在 2.1 里换成了 {@link EventQuery}，但它仍然钉死一段会话
 * （{@code searchEvents(sessionId, query)}）；本仓库要的是"跨会话"，所以这条 SQL 仍在自己手里。
 * 查询形状照 {@code EventQuery} 的维度来（关键词、匹配模式、时间下界、消息类型、页码、每页条数），
 * 名字也一致——"同一个查询"在单会话与跨会话下应该是同一种表达。
 *
 * <p>与 2.0 的一处差别：2.1 的事件表没有 {@code archived} 列了。压缩不再把早期事件"归档"，
 * 而是在窗口前插一条压缩边界、旧事件原样留在表里。所以这里没有 {@code excludeArchived} 这一档：
 * 默认就是"全部历史都查得到"——这正是召回唯一的价值来源。
 *
 * <p>{@code synthetic} 固定排除：压缩摘要与每轮钉住的提示词都不是"我说过的话"，
 * 召回它们只是白占上下文。它不是调用方可调的参数，所以不进 {@link Search}。
 */
public interface CrossSessionEvents {

    /**
     * 按条件在全部会话里查找，顺序与框架的读入口一致：{@code seq} 升序，再按
     * {@code page} / {@code pageSize} 前向切片。
     *
     * @param search 查询条件
     * @return 这一页的事件，没有命中时是空列表
     */
    List<SessionEvent> find(Search search);

    /**
     * 跨会话检索的条件。
     *
     * @param keywords 关键词，至少一个；空串与重复项会被剔掉
     * @param matchMode {@code ANY} 命中一个即可，{@code ALL} 要求全中
     * @param since 时间下界，可以为 {@code null}
     * @param messageTypes 只看这几类消息，空集表示不限
     * @param page 第几页，从 0 开始；负数按 0
     * @param pageSize 每页几条；小于 1 用默认值，超过上限按上限
     */
    record Search(List<String> keywords, MatchMode matchMode, Instant since,
                  Set<MessageType> messageTypes, int page, int pageSize) {

        /** 没指定条数时用这个。 */
        public static final int DEFAULT_PAGE_SIZE = 20;

        /** 一次最多回多少条：召回是给模型看的，不是导出。 */
        public static final int MAX_PAGE_SIZE = 100;

        /** 关键词上限，与框架的 {@code EventQuery} 同值。 */
        public static final int MAX_KEYWORDS = 20;

        /** 关键词之间怎么组合。 */
        public enum MatchMode {

            /** 命中任一关键词即可。 */
            ANY,

            /** 每个关键词都要命中。 */
            ALL
        }

        public Search {
            keywords = keywords == null ? List.of()
                    : keywords.stream()
                            .filter(keyword -> keyword != null && !keyword.isBlank())
                            .distinct()
                            .toList();
            if (keywords.isEmpty()) {
                throw new IllegalArgumentException("关键词至少要有一个");
            }
            if (keywords.size() > MAX_KEYWORDS) {
                throw new IllegalArgumentException(
                        "关键词最多 " + MAX_KEYWORDS + " 个，收到 " + keywords.size() + " 个");
            }
            matchMode = matchMode == null ? MatchMode.ANY : matchMode;
            messageTypes = messageTypes == null || messageTypes.isEmpty()
                    ? Set.of()
                    : Set.copyOf(messageTypes);
            page = Math.max(page, 0);
            pageSize = pageSize <= 0 ? DEFAULT_PAGE_SIZE : Math.min(pageSize, MAX_PAGE_SIZE);
        }
    }
}
