package io.github.claw4j.agent.cache;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.cache.semantic.SemanticCache;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.vectorstore.VectorStore;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 语义缓存的命中与写入计数（ADR-0071）。
 *
 * <p>这一层要回答的问题是"缓存到底省了没有"：命中时这一轮根本没有模型调用，指标上是
 * "没有数据"——与"服务挂了"长得一样。没有这两个数，调相似度阈值只能靠感觉。
 */
class MeasuredSemanticCacheTest {

    @Test
    @DisplayName("命中记 hit、没命中记 miss（ADR-0071）")
    void hitAndMissAreCounted() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        FakeCache delegate = new FakeCache();
        delegate.set("问过的", answer());
        SemanticCache cache = MeasuredSemanticCache.wrap(delegate, meters);

        assertThat(cache.get("问过的")).isPresent();
        assertThat(cache.get("没问过")).isEmpty();

        assertThat(lookups(meters, "hit")).isEqualTo(1.0);
        assertThat(lookups(meters, "miss")).as("命中率的分母是两个数之和，漏一个就算不准").isEqualTo(1.0);
    }

    @Test
    @DisplayName("advisor 走的两参 get 也计数：它才是生产上真正被调的那个（ADR-0071）")
    void contextualLookupIsCountedToo() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        FakeCache delegate = new FakeCache();
        delegate.set("问过的", answer(), "上下文");
        SemanticCache cache = MeasuredSemanticCache.wrap(delegate, meters);

        assertThat(cache.get("问过的", "上下文")).isPresent();
        assertThat(cache.get("问过的", "另一个上下文")).isEmpty();

        assertThat(lookups(meters, "hit"))
                .as("只统计单参版本的话，生产上一次都不会记到").isEqualTo(1.0);
        assertThat(lookups(meters, "miss")).isEqualTo(1.0);
    }

    @Test
    @DisplayName("写进缓存记一次 store（ADR-0071）")
    void storesAreCounted() {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        SemanticCache cache = MeasuredSemanticCache.wrap(new FakeCache(), meters);

        cache.set("问过的", answer());
        cache.set("问过的", answer(), Duration.ofHours(1));
        cache.set("问过的", answer(), "上下文");

        assertThat(meters.get(MeasuredSemanticCache.METRIC_STORES).counter().count())
                .as("三个 set 重载都是写入：只数其中一个会漏掉 advisor 那条路径").isEqualTo(3.0);
    }

    @Test
    @DisplayName("转发不改变行为：clear 与 getStore 直接交给被包装的那一个（ADR-0071）")
    void forwardsRemainingMethods() {
        FakeCache delegate = new FakeCache();
        SemanticCache cache = MeasuredSemanticCache.wrap(delegate, new SimpleMeterRegistry());
        cache.set("问过的", answer());

        cache.clear();

        assertThat(delegate.entries).as("包一层不能把清空吞掉").isEmpty();
        assertThat(cache.getStore()).as("取存储的那条路径不能被壳挡住").isSameAs(delegate.store);
    }

    @Test
    @DisplayName("没有注册表就返回原对象：观测没开不该多一层壳（ADR-0071）")
    void withoutRegistryItIsAPassthrough() {
        FakeCache delegate = new FakeCache();

        assertThat(MeasuredSemanticCache.wrap(delegate, null)).isSameAs(delegate);
    }

    private static double lookups(SimpleMeterRegistry meters, String outcome) {
        Counter counter = meters.get(MeasuredSemanticCache.METRIC_LOOKUPS).tag("outcome", outcome).counter();
        return counter == null ? 0.0 : counter.count();
    }

    private static ChatResponse answer() {
        return ChatResponse.builder()
                .generations(List.of(new Generation(new AssistantMessage("上次答过的"))))
                .build();
    }

    /** 用两张表分别模拟单参与带上下文的两参存储：两个键的组合由框架定，这里不猜。 */
    private static final class FakeCache implements SemanticCache {

        private final Map<String, ChatResponse> entries = new HashMap<>();

        private final VectorStore store = new VectorStore() {
            @Override
            public void add(List<org.springframework.ai.document.Document> documents) {
            }

            @Override
            public void delete(List<String> ids) {
            }

            @Override
            public void delete(org.springframework.ai.vectorstore.filter.Filter.Expression expression) {
            }

            @Override
            public List<org.springframework.ai.document.Document> similaritySearch(
                    org.springframework.ai.vectorstore.SearchRequest request) {
                return List.of();
            }
        };

        @Override
        public void set(String queryHash, ChatResponse response) {
            entries.put(queryHash, response);
        }

        @Override
        public void set(String queryHash, ChatResponse response, Duration ttl) {
            entries.put(queryHash, response);
        }

        @Override
        public void set(String queryHash, ChatResponse response, String contextHash) {
            entries.put(queryHash + "|" + contextHash, response);
        }

        /** 2.1 新增的四参写入：这里只关心"被调用了一次"，落的键与三参版本相同。 */
        @Override
        public void set(String queryHash, ChatResponse response, String contextHash, Duration ttl) {
            entries.put(queryHash + "|" + contextHash, response);
        }

        @Override
        public Optional<ChatResponse> get(String queryHash) {
            return Optional.ofNullable(entries.get(queryHash));
        }

        @Override
        public Optional<ChatResponse> get(String queryHash, String contextHash) {
            return Optional.ofNullable(entries.get(queryHash + "|" + contextHash));
        }

        @Override
        public void clear() {
            entries.clear();
        }

        @Override
        public VectorStore getStore() {
            return store;
        }
    }
}
