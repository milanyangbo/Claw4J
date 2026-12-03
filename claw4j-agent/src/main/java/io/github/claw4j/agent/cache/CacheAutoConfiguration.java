package io.github.claw4j.agent.cache;

import io.github.claw4j.agent.advisor.AdvisorOrder;
import io.github.claw4j.model.config.EmbeddingAutoConfiguration;
import io.github.claw4j.model.config.QwenModelCondition;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.ai.chat.cache.semantic.SemanticCache;
import org.springframework.ai.chat.cache.semantic.SemanticCacheAdvisor;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.redis.RedisVectorStore;
import org.springframework.ai.vectorstore.redis.cache.semantic.DefaultSemanticCache;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import reactor.core.scheduler.Schedulers;
import redis.clients.jedis.RedisClient;

/**
 * 语义缓存的装配（M3-05）。
 *
 * <p>整套用框架的：Advisor 是 {@link SemanticCacheAdvisor}，存储是 {@link DefaultSemanticCache}
 * （Redis Stack）。这里只负责装配与一个 order，没有自己的存储实现、清理任务与指标。
 *
 * <p>整份配置挂在 {@link QwenModelCondition} 上：缓存靠向量判断"这个问题问过没有"，而向量只有
 * 通义有（DeepSeek 没有 embedding 接口）。只配 DeepSeek 的环境里缓存整套不装，对话照常。
 *
 * <p>缓存是强依赖：{@code DefaultSemanticCache} 在 {@code afterPropertiesSet} 之前不会建索引，
 * 而它不走 Spring 生命周期，所以要在这里显式调一次，那一步连不上 Redis 就启动失败。框架的
 * {@code adviseCall} 调 {@code get}/{@code set} 时也没有 try/catch，运行中 Redis 挂掉会让这一轮
 * 报错。这两条不再包一层去抹平，抹平就是自研，见 {@code docs/agents/alignment.md}。
 *
 * <p>开关用 {@code @ConditionalOnProperty} 而不是 properties 里一个 boolean：同一个键在两处判断
 * 迟早会不一致（pitfalls 第十条）。而且它挂在类上，关掉之后客户端、存储、Advisor 一个都不装。
 */
@AutoConfiguration(after = EmbeddingAutoConfiguration.class)
@ConditionalOnClass({SemanticCache.class, SemanticCacheAdvisor.class, RedisVectorStore.class})
@Conditional(QwenModelCondition.class)
@ConditionalOnProperty(value = "claw4j.advisor.cache.enabled", matchIfMissing = true)
@EnableConfigurationProperties(CacheProperties.class)
public class CacheAutoConfiguration {

    /**
     * 缓存实例的客户端。jedis 7 的 {@code RedisClient.create(URI)} 接受 {@code redis://} 形式的地址。
     *
     * @param properties 缓存配置，取 {@code redis-uri}
     * @return Redis 客户端，上下文关闭时随之关闭
     */
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(RedisClient.class)
    public RedisClient cacheRedisClient(CacheProperties properties) {
        return RedisClient.create(properties.redisUri());
    }

    /**
     * 框架的 Redis 实现，外面包一层只数命中与写入的壳（ADR-0071）。
     *
     * <p>{@code afterPropertiesSet} 必须手动调：{@code DefaultSemanticCache} 内部是
     * {@code new RedisVectorStore(...)}，而索引创建写在 {@code RedisVectorStore#afterPropertiesSet}
     * 里，Spring 生命周期管不到那个对象。不调就是"索引不存在"，第一次读写直接报错。
     *
     * <p>包在返回处而不是包成另一个 bean：命中判定仍由框架的 {@code get} 决定，这里只数它的返回；
     * 两个 bean 并存会让注入方拿到未计数的那一个。
     *
     * @param cacheRedisClient Redis 客户端
     * @param embeddings       向量模型，判断"问过没有"
     * @param properties       缓存配置，取相似度阈值
     * @param meters           指标注册表；没开观测时拿不到，那时返回原对象
     * @return 语义缓存（计数版）
     */
    @Bean
    @ConditionalOnMissingBean(SemanticCache.class)
    public SemanticCache semanticCache(RedisClient cacheRedisClient, EmbeddingModel embeddings,
                                       CacheProperties properties, ObjectProvider<MeterRegistry> meters) {
        DefaultSemanticCache cache = DefaultSemanticCache.builder()
                .embeddingModel(embeddings)
                .jedisClient(cacheRedisClient)
                .similarityThreshold(properties.similarityThreshold())
                .build();
        ((RedisVectorStore) cache.getStore()).afterPropertiesSet();
        return MeasuredSemanticCache.wrap(cache, meters.getIfAvailable());
    }

    /**
     * 框架的缓存 Advisor。注册成 bean 就会被 {@code AgentAutoConfiguration#chatClient} 的
     * {@code defaultAdvisors} 收走，调用方不需要知道有缓存这回事。
     *
     * <p>order 见 {@link AdvisorOrder#SEMANTIC_CACHE}：比记忆大、比工具循环与脱敏小。
     *
     * @param cache 语义缓存
     * @return 命中即返回上次答案的 advisor
     */
    @Bean
    @ConditionalOnMissingBean(SemanticCacheAdvisor.class)
    public SemanticCacheAdvisor semanticCacheAdvisor(SemanticCache cache) {
        return new SemanticCacheAdvisor(cache, AdvisorOrder.SEMANTIC_CACHE, Schedulers.boundedElastic());
    }
}
