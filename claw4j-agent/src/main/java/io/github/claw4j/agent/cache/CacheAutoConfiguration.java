package io.github.claw4j.agent.cache;

import io.github.claw4j.agent.advisor.AdvisorOrder;
import io.github.claw4j.domain.ContextKeys;
import io.github.claw4j.domain.principal.Principal;
import io.github.claw4j.model.config.EmbeddingAutoConfiguration;
import io.github.claw4j.model.config.QwenModelCondition;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.ai.chat.cache.semantic.SemanticCache;
import org.springframework.ai.chat.cache.semantic.SemanticCacheAdvisor;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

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
        return SemanticCacheAdvisor.builder()
                .cache(cache)
                // 2.1 把"上下文哈希"换成了一个显式的范围：不给就会 NPE（框架在
                // extractContextHash 里直接调它，没有 null 检查）。语义见 scopeOf。
                .scopeResolver(CacheAutoConfiguration::scopeOf)
                .order(AdvisorOrder.SEMANTIC_CACHE)
                .scheduler(Schedulers.boundedElastic())
                .build();
    }

    /**
     * 一条缓存条目属于谁：同一个人 + 同一份系统提示词。
     *
     * <p>两部分都要。只按人分，改了提示词（换了模型、改了权限范围、换了人格）之后旧答案仍会命中，
     * 而提示词里恰好写着"你能看哪些数据"；只按提示词分，两个权限不同但提示词相同的人会互相看到
     * 对方的答案——现在提示词里有数据范围，这种情况少，但少不等于没有。
     *
     * <p>无身份时给一个固定值而不是 {@code null}：框架把空范围当成"没有上下文哈希"，
     * 退化成全局命中，那是最坏的一种。本仓库的通道在入口就认人，这一档只是兜底。
     *
     * @param request 这一轮的请求
     * @return 范围串
     */
    private static String scopeOf(ChatClientRequest request) {
        Object candidate = request.context().get(ContextKeys.PRINCIPAL);
        String owner = candidate instanceof Principal principal && principal.userId() != null
                && !principal.userId().isBlank()
                ? principal.userId()
                : "anonymous";
        StringBuilder system = new StringBuilder();
        for (Message message : request.prompt().getInstructions()) {
            if (message.getMessageType() == MessageType.SYSTEM) {
                system.append(Objects.requireNonNullElse(message.getText(), ""));
            }
        }
        return owner + "|" + sha256(system.toString());
    }

    /**
     * SHA-256 的十六进制串。
     *
     * @param text 原文
     * @return 64 位十六进制
     */
    private static String sha256(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(text.getBytes(StandardCharsets.UTF_8)));
        }
        catch (NoSuchAlgorithmException impossible) {
            // 每个 JVM 都必须有 SHA-256；没有的话整个进程都不该继续。
            throw new IllegalStateException("JVM 里没有 SHA-256", impossible);
        }
    }
}
