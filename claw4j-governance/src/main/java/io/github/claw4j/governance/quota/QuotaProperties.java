package io.github.claw4j.governance.quota;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.ZoneId;

/**
 * 用量与并发的两个上限（ADR-0059）。
 *
 * <p>放在一起是因为它们回答同一个问题——<b>这个部署允许多少</b>：一个人一个窗口能用多少 token、
 * 整机同时跑多少轮。读它们的人只需要看一节配置。
 *
 * <p>两个数都用 {@code 0} 表示"不限"，而不是用 {@code -1} 或"缺省即无限"：
 * 前者是配置里一眼能读懂的写法，后者要靠读代码才知道。
 *
 * @param tokensPerUserPerDay 每个用户每个额度窗口能用的 token 数；{@code 0} 表示不限
 * @param maxConcurrentTurns 整机同时在跑的轮数上限；{@code 0} 表示不限
 * @param zone 额度窗口按哪个时区算；容器默认 UTC，差八小时会让晚上八点后的用量落进另一个窗口
 * @param atHour 额度窗口几点换一个新的（0–23）。默认 4，与 OpenClaw 的 {@code atHour} 同值：
 *     凌晨四点换窗口，跨夜的那场对话不会被劈成两半
 */
@ConfigurationProperties("claw4j.quota")
public record QuotaProperties(long tokensPerUserPerDay, int maxConcurrentTurns,
                              ZoneId zone, int atHour) {

    /**
     * 与 {@code claw4j.agent.zone} 同值。
     *
     * <p>两个模块各管各的，不为了一个默认值互相依赖——governance 不认识 agent 的配置类。
     */
    public static final String DEFAULT_ZONE = "Asia/Shanghai";

    /**
     * 默认 4 点换窗口。
     *
     * <p>与 OpenClaw 的 {@code sessions.reset.atHour} 同值（默认 4）：那是一个"人还在睡"的时刻，
     * 换窗口不会打断一场正在进行的对话。设 0 就是自然日零点。
     */
    public static final int DEFAULT_AT_HOUR = 4;

    /**
     * 默认不限额。
     *
     * <p>这个数取决于合同与预算，拍一个默认值会让第一天上线的用户撞线。开关本身就是
     * "要不要限"的那个决定，它不该藏在默认值里。
     */
    public static final long DEFAULT_TOKENS_PER_USER_PER_DAY = 0L;

    /**
     * 默认不限并发。
     *
     * <p>部署的 CPU、内存、供应商配额三者共同决定这个数，没有一个放之四海的默认值。
     * {@code application.yml} 里配了 32（与流式池的 {@code maxPoolSize} 同数）作为本仓的取值。
     */
    public static final int DEFAULT_MAX_CONCURRENT_TURNS = 0;

    public QuotaProperties {
        // 负数不是一个可以解释的上限；归一到"不限"，与不写同一个行为。
        tokensPerUserPerDay = Math.max(tokensPerUserPerDay, 0L);
        maxConcurrentTurns = Math.max(maxConcurrentTurns, 0);
        zone = zone == null ? ZoneId.of(DEFAULT_ZONE) : zone;
        // 越界的小时不是"某个更奇怪的窗口"，是一个配错了的值：归到默认，而不是悄悄按 0 点算。
        atHour = atHour < 0 || atHour > 23 ? DEFAULT_AT_HOUR : atHour;
    }

    /**
     * 全默认的一份：不限额、不限并发、业务时区、4 点换窗口。
     *
     * @return 全默认的配置
     */
    public static QuotaProperties defaults() {
        return new QuotaProperties(DEFAULT_TOKENS_PER_USER_PER_DAY, DEFAULT_MAX_CONCURRENT_TURNS,
                null, DEFAULT_AT_HOUR);
    }

    /**
     * 额度开了没有。
     *
     * @return true 表示配了上限
     */
    public boolean quotaEnabled() {
        return tokensPerUserPerDay > 0;
    }
}
