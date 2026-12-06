package io.github.claw4j.agent.cache;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 语义缓存的配置。
 *
 * <p>只有两项：框架的 {@code DefaultSemanticCache} 能配的东西里，只有相似度阈值需要改默认值（它默认 0.8）。
 * TTL、清理间隔、上下文维度它没有，本类也不补。
 *
 * <p>字段用包装类型：配置绑定对缺失的键只能传 null，原始类型会被填成 0，而阈值 0 等于任何候选都算命中。
 *
 * <p>没有 {@code enabled} 字段：总开关由 {@code CacheAutoConfiguration} 类上那个
 * {@code @ConditionalOnProperty} 判，关掉即整套不装。同一个键在两处判断迟早会不一致。
 *
 * @param similarityThreshold 余弦相似度到多少算「同一个问题」
 * @param redisUri 缓存实例的地址；语义缓存落 Redis Stack（RediSearch + RedisJSON）
 */
@ConfigurationProperties("claw4j.advisor.cache")
public record CacheProperties(Double similarityThreshold, String redisUri) {

    /** 默认与本机 compose 里的那个服务一致。 */
    public static final String DEFAULT_REDIS_URI = "redis://127.0.0.1:6379";

    /**
         * 默认阈值 0.93，宁漏不误。
         *
         * <p>实测 {@code text-embedding-v3} 下：同义改写 0.91~0.95、换指标 0.91~0.92、换区域 0.90、换时间
         * 0.995。纯阈值挡不住「换时间」，那是框架缺少「实体」这一维的代价；0.93 挡得住换区域与换指标，代价是
         * 漏掉措辞差得多的同义改写。漏只是没省到钱，误是给出另一个问题的答案。
         *
         * <p>逐条实测数据与取舍在 {@code docs/design/semantic-cache.md}。
         */
    public static final double DEFAULT_SIMILARITY_THRESHOLD = 0.93;

    public CacheProperties {
        // 越界一律落回默认值：0 或负数会让"任何候选都命中"，>1 则永远不命中，
        // 两者都不是"配置错了一点"，而是"这个功能变成了另一件事"。
        similarityThreshold = (similarityThreshold == null
                || similarityThreshold <= 0 || similarityThreshold > 1)
                ? DEFAULT_SIMILARITY_THRESHOLD : similarityThreshold;
        redisUri = (redisUri == null || redisUri.isBlank()) ? DEFAULT_REDIS_URI : redisUri;
    }

    /** 全部走默认值：阈值 0.93、本机 Redis。 */
    public static CacheProperties defaults() {
        return new CacheProperties(null, null);
    }
}
