package io.github.claw4j.agent.schedule;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * 定时调度的五个数：多久扫一次、一次最多几条、连着坏几次就停、占一条占多久、跑完的会话留多久。
 *
 * <p>{@code scanInterval} 与 {@code @Scheduled} 的占位符读同一个键，而调度注解在容器启动时就要拿
 * 值，那时属性绑定可能还没完成。所以本对象不读它，也不能静默归一——{@code PT0S} 在这里被改成 30
 * 秒，调度器那边照样拿到 0，而 {@code fixedDelay=0} 是一个热循环在打库。
 *
 * <p>另外四个数越界直接抛：{@code maxPerScan=0} 是谁都不跑，{@code failureThreshold=0} 是第一次
 * 失败就停用，{@code lease<=0} 是没有租约，{@code sessionRetention=0} 是跑完立刻删记录。四种都
 * 不报错，只会在某天被问「它怎么不跑了」。
 *
 * <p>失败阈值取 3：一次失败多半是模型抽风或网络抖动，两次可疑，三次连着坏基本是配置或权限问题。
 *
 * <p>总开关不在这里：{@code claw4j.schedule.enabled} 的读者是那个 {@code @Bean} 上的
 * {@code @ConditionalOnProperty}。
 *
 * @param scanInterval 扫描间隔，默认 30 秒。它只由 {@code @Scheduled} 读取
 * @param maxPerScan 一次扫描最多认领几条，默认 5
 * @param failureThreshold 连续失败几次自动停用，默认 3
 * @param lease 一条被认领之后占多久，默认 5 分钟
 * @param sessionRetention 一次定时运行留下的会话留多久，默认 24 小时。它与「人的对话留 30 天」是
 *     两条口径（OpenClaw 的 {@code cron.sessionRetention} 默认也是 24h）
 */
@ConfigurationProperties("claw4j.schedule")
public record ScheduleProperties(Duration scanInterval,
                                 Integer maxPerScan,
                                 Integer failureThreshold,
                                 Duration lease,
                                 Duration sessionRetention) {

    public static final Duration DEFAULT_SCAN_INTERVAL = Duration.ofSeconds(30);

    public static final int DEFAULT_MAX_PER_SCAN = 5;

    public static final int DEFAULT_FAILURE_THRESHOLD = 3;

    /**
     * 租约默认 5 分钟。
     *
     * <p>要长于一次 run 的常见耗时，否则另一个实例会把还在跑的那条抢走；又要短到进程崩了
     * 之后不必等一小时。一轮跑不完本来就会撞预算上限停下来，所以不必照顾特别长的那种。
     */
    public static final Duration DEFAULT_LEASE = Duration.ofMinutes(5);

    /** 定时运行的会话留存，默认 24 小时，与 OpenClaw 的 {@code cron.sessionRetention} 同值。 */
    public static final Duration DEFAULT_SESSION_RETENTION = Duration.ofHours(24);

    public ScheduleProperties {
        scanInterval = scanInterval == null ? DEFAULT_SCAN_INTERVAL : scanInterval;
        if (scanInterval.isNegative() || scanInterval.isZero()) {
            throw new IllegalArgumentException(
                    "claw4j.schedule.scan-interval 必须为正：" + scanInterval
                            + "。它由 @Scheduled 直接读取原文，归一回默认只会让调度器与配置对不上");
        }
        maxPerScan = maxPerScan == null ? DEFAULT_MAX_PER_SCAN : maxPerScan;
        if (maxPerScan <= 0) {
            throw new IllegalArgumentException(
                    "claw4j.schedule.max-per-scan 必须为正：" + maxPerScan
                            + "。0 的意思是“一条都不跑”，而那看起来和“没有到点的任务”一模一样");
        }
        failureThreshold = failureThreshold == null ? DEFAULT_FAILURE_THRESHOLD : failureThreshold;
        if (failureThreshold <= 0) {
            throw new IllegalArgumentException(
                    "claw4j.schedule.failure-threshold 必须为正：" + failureThreshold
                            + "。0 会让第一次失败就停用一个每天都在用的任务");
        }
        lease = lease == null ? DEFAULT_LEASE : lease;
        if (lease.isNegative() || lease.isZero()) {
            throw new IllegalArgumentException(
                    "claw4j.schedule.lease 必须为正：" + lease
                            + "。没有租约，认领之后崩溃的那条任务没人敢再跑");
        }
        sessionRetention = sessionRetention == null ? DEFAULT_SESSION_RETENTION : sessionRetention;
        if (sessionRetention.isNegative() || sessionRetention.isZero()) {
            throw new IllegalArgumentException(
                    "claw4j.schedule.session-retention 必须为正：" + sessionRetention
                            + "。0 的意思是“这次运行的记录立刻删掉”，那与“留着能查”相反");
        }
    }

    public static ScheduleProperties defaults() {
        return new ScheduleProperties(null, null, null, null, null);
    }
}
