package io.github.claw4j.agent.cache;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.ai.chat.cache.semantic.SemanticCache;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.vectorstore.VectorStore;

import java.time.Duration;
import java.util.Objects;
import java.util.Optional;

/**
 * 给语义缓存数命中与写入。
 *
 * <p>为什么需要这一层：{@code SemanticCacheAdvisor} 的 {@code adviseCall} 只有 get → 命中就返回、未命中就
 * nextCall + set，全程不产出 observation、也不往请求上下文写标记。而命中时这一轮根本没有模型调用，指标上
 * 是「没有数据」——与「服务挂了」长得一样。
 *
 * <p>这不是把缓存重写一遍：命中判定完全由被包装的 {@code get} 返回决定，这里只数它的返回。
 *
 * <p>指标不带 baseUnit：{@code {lookup}} 这种注解单位在 Prometheus 侧会被渲染成 {@code __lookup__}。
 */
final class MeasuredSemanticCache implements SemanticCache {

    /** 查了几次、中了没有。tag {@code outcome} 只有 hit / miss 两个值。 */
    static final String METRIC_LOOKUPS = "claw4j.semantic_cache.lookups";

    /** 写进缓存几次。与 lookups 分开：写入失败时这一轮会抛出去，缺的那一条要能看出来。 */
    static final String METRIC_STORES = "claw4j.semantic_cache.stores";

    private final SemanticCache delegate;

    private final MeterRegistry meters;

    /**
     * 包一层；没有注册表就把原对象还回去。
     *
     * <p>与 {@code ExportHealthSpanExporter.wrap} 同一个约定：观测没开就不该多一层壳。
     *
     * @param meters   指标注册表，可为 null
     * @return 计数版，或原对象
     */
    static SemanticCache wrap(SemanticCache delegate, MeterRegistry meters) {
        Objects.requireNonNull(delegate, "delegate");
        return meters == null ? delegate : new MeasuredSemanticCache(delegate, meters);
    }

    private MeasuredSemanticCache(SemanticCache delegate, MeterRegistry meters) {
        this.delegate = delegate;
        this.meters = meters;
    }

    @Override
    public Optional<ChatResponse> get(String queryHash) {
        return count(delegate.get(queryHash));
    }

    /**
     * 两参是 advisor 真正调的那个（带上下文哈希）。
     *
     * <p>直接委托给 {@code delegate} 的两参版本，不绕回自己的单参：接口的默认实现自己知道两个哈希怎么组合，
     * 这里拼一遍就可能与之不同——统计一次与算对一次，先保证后者。
     *
     * @param queryHash 问题哈希
     * @return 命中的响应
     */
    @Override
    public Optional<ChatResponse> get(String queryHash, String contextHash) {
        return count(delegate.get(queryHash, contextHash));
    }

    @Override
    public void set(String queryHash, ChatResponse response) {
        delegate.set(queryHash, response);
        store();
    }

    @Override
    public void set(String queryHash, ChatResponse response, Duration ttl) {
        delegate.set(queryHash, response, ttl);
        store();
    }

    @Override
    public void set(String queryHash, ChatResponse response, String contextHash) {
        delegate.set(queryHash, response, contextHash);
        store();
    }

    /**
     * 四参写入：范围与 TTL 一起给。
     *
     * <p>直接委托，不自己拆成「先 set 再 set ttl」：那是两次写入，命中一次、写两次，计数器会翻倍。
     *
     * @param queryHash 问题哈希
     * @param response 要缓存的回答
     * @param ttl 存活多久
     */
    @Override
    public void set(String queryHash, ChatResponse response, String contextHash, Duration ttl) {
        delegate.set(queryHash, response, contextHash, ttl);
        store();
    }

    @Override
    public void clear() {
        delegate.clear();
    }

    @Override
    public VectorStore getStore() {
        return delegate.getStore();
    }

    private Optional<ChatResponse> count(Optional<ChatResponse> hit) {
        Counter.builder(METRIC_LOOKUPS)
                .tag("outcome", hit != null && hit.isPresent() ? "hit" : "miss")
                .register(meters)
                .increment();
        return hit;
    }

    private void store() {
        Counter.builder(METRIC_STORES).register(meters).increment();
    }
}
