package io.github.claw4j.governance.prompt;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;

/**
 * 提示词存档的开关与保留期（ADR-0063）。
 *
 * <p><b>默认关</b>：这张表里存的是业务正文。开观测是为了排障，不是为了给数据库多一份
 * 敏感数据副本；要不要存，得由部署的人按合规要求说。
 *
 * <p>打开之后保留期与条数上限默认取与审计同一口径（30 天 / 10 万行）。两个数都能改，
 * 但<b>改坏就起不来</b>：非正数的保留期意味着"永远不清"，那张表会一直长，而没人会发现。
 *
 * @param enabled 开不开。关着时一个 bean 都不建，一次库都不碰
 * @param retention 保留多久。超过就删。必须为正
 * @param maxRows 最多留多少行。超过就删最旧的。必须为正
 */
@ConfigurationProperties("claw4j.prompt-archive")
public record PromptArchiveProperties(Boolean enabled, Duration retention, Integer maxRows) {

    /** 与 {@code AuditLedger} 同一个值：审计留 30 天，提示词没有理由更久。 */
    public static final Duration DEFAULT_RETENTION = Duration.ofDays(30);

    /** 与 {@code AuditLedger} 同一个值。按每行几 KB 算，10 万行约几百 MB。 */
    public static final int DEFAULT_MAX_ROWS = 100_000;

    /**
     * 归一并在越界时失败。
     *
     * <p>不夹逼：把 {@code 0} 夹成 30 天，等于替部署改了它的保留承诺；而"以为配了、其实没生效"
     * 正是这条链上最容易发生的那类错。
     */
    public PromptArchiveProperties {
        enabled = Boolean.TRUE.equals(enabled);
        retention = retention == null ? DEFAULT_RETENTION : retention;
        maxRows = maxRows == null ? DEFAULT_MAX_ROWS : maxRows;
        if (enabled && (retention.isZero() || retention.isNegative())) {
            throw new IllegalArgumentException(
                    "claw4j.prompt-archive.retention 必须为正：" + retention + "；只想关掉就设 enabled=false");
        }
        if (maxRows < 1) {
            throw new IllegalArgumentException("claw4j.prompt-archive.max-rows 必须为正：" + maxRows);
        }
    }

    /** 没配时的取值：关。 */
    public static PromptArchiveProperties disabled() {
        return new PromptArchiveProperties(false, null, null);
    }
}
