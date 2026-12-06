package io.github.claw4j.agent.session;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * 会话存储的可调项。
 *
 * <p>前两项与部署相关，中间三项与压缩相关，最后一项是清理间隔。没有"要不要用记忆"这个选项，也没有
 * "换实现"这个选项。
 *
 * @param schema 会话表所在的 schema，默认 {@value SessionSchema#DEFAULT_SCHEMA}
 * @param poolSize 会话连接池大小，默认 2：每轮一写一读的小事务，给多了只是占连接
 * @param contextWindow 上下文窗口的 token 数，压缩阈值按它的比例算。这是模型的元数据，而本仓库没有
 *     模型目录，暂放在这个命名空间；换模型只改这一个数
 * @param triggerRatio 到窗口的百分之多少就压，默认 0.5：留一半给"压完之后的这一轮"。比 OpenClaw
 *     保守——它按 {@code min(75% 窗口, 窗口 − reserve)} 触发，前提是有 overflow recovery
 * @param eventsToKeep 压缩时保留最近多少条事件不压，与框架 {@code CompactionWindow.DEFAULT_WINDOW}
 *     同值。OpenClaw 那边是 20000 token 的预算，这里是条数
 * @param cleanupInterval 过期会话的清理间隔。本类不读它，读的是 {@link SessionExpirySweep} 上
 *     {@code @Scheduled} 的占位符；出现在这里只为了在绑定期把坏值挡下来——{@code PT0S} 会让清理
 *     退化成热循环
 */
@ConfigurationProperties("claw4j.advisor.session")
public record SessionMemoryProperties(String schema, int poolSize,
                                      int contextWindow, double triggerRatio, int eventsToKeep,
                                      Duration cleanupInterval) {

    /** 连接池的默认值。 */
    public static final int DEFAULT_POOL_SIZE = 2;

    /** deepseek-chat 的上下文窗口是 64k，这里取 65536。 */
    public static final int DEFAULT_CONTEXT_WINDOW = 65536;

    public static final double DEFAULT_TRIGGER_RATIO = 0.5;

    public static final int DEFAULT_EVENTS_TO_KEEP = 20;

    /**
     * 保留窗口的下限。{@code WindowCompactionStrategy} 的 {@code overlapSize} 默认 2 且必须
     * 小于保留条数，所以配成 1 或 2 会让 {@code build()} 抛异常。在绑定期就拒掉，报错说的是
     * "claw4j.advisor.session.events-to-keep 不能小于 3"，而不是框架那句
     * "overlapSize (2) must be less than maxEventsToKeep (2)"。
     */
    public static final int MIN_EVENTS_TO_KEEP = 3;

        /** 保留窗口配小了是启动失败，不是夹到 {@link #MIN_EVENTS_TO_KEEP}。 */
    private static int eventsToKeepOrFail(int configured) {
        if (configured <= 0) {
            return DEFAULT_EVENTS_TO_KEEP;
        }
        if (configured < MIN_EVENTS_TO_KEEP) {
            throw new IllegalArgumentException(
                    "claw4j.advisor.session.events-to-keep 不能小于 " + MIN_EVENTS_TO_KEEP
                            + "（配的是 " + configured + "）：压缩策略的 overlapSize 默认 2 且必须小于保留条数");
        }
        return configured;
    }

    /** 与 {@code SessionCleanup} 占位符里的 {@code PT1H} 同一个数：那边是"没配时的兜底"，这里是"归一后的值"。 */
    public static final Duration DEFAULT_CLEANUP_INTERVAL = Duration.ofHours(1);

    public SessionMemoryProperties {
        schema = (schema == null || schema.isBlank()) ? SessionSchema.DEFAULT_SCHEMA : schema.trim();
        poolSize = poolSize <= 0 ? DEFAULT_POOL_SIZE : poolSize;
        contextWindow = contextWindow <= 0 ? DEFAULT_CONTEXT_WINDOW : contextWindow;
        // 1.0 与 0 一样是错的：等于"永远压"或者"窗口满了才压"，两种都退化成没有压缩。
        triggerRatio = (triggerRatio <= 0 || triggerRatio >= 1) ? DEFAULT_TRIGGER_RATIO : triggerRatio;
        eventsToKeep = eventsToKeepOrFail(eventsToKeep);
        // 这一项不能归一，只能拒绝：调度器读的是占位符里的原文，这里悄悄改成 1 小时
        // 并不会改变它拿到的值，只会让"配置写的是 0"这件事查不出来。
        if (cleanupInterval == null) {
            cleanupInterval = DEFAULT_CLEANUP_INTERVAL;
        } else if (cleanupInterval.isNegative() || cleanupInterval.isZero()) {
            throw new IllegalArgumentException(
                    "claw4j.advisor.session.cleanup-interval 必须为正：" + cleanupInterval
                            + "。它由 @Scheduled 直接读取原文，归一回默认只会让调度器与配置对不上");
        }
    }

    /** 压缩阈值：按窗口比例算，不是一个写死的绝对数。 */
    public int compactionThreshold() {
        return compactionThreshold(contextWindow);
    }

    /**
     * 按给定窗口算压缩阈值。
     *
     * <p>为什么不直接用 {@link #contextWindow}：窗口现在是模型的元数据（ADR-0035），
     * 装配时从目录取；这一项只在目录拿不到时兜底。两处都能算，就必须有一个入口接受"外部传进来的窗口"。
     *
     * @param window 当次生效的上下文窗口
     * @return 触发压缩的 token 数
     */
    public int compactionThreshold(int window) {
        int effective = window <= 0 ? contextWindow : window;
        return (int) Math.round(effective * triggerRatio);
    }

    /** 全部走默认值。 */
    public static SessionMemoryProperties defaults() {
        return new SessionMemoryProperties(null, 0, 0, 0, 0, null);
    }
}
