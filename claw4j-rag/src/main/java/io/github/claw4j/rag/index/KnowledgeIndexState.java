package io.github.claw4j.rag.index;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 知识库同步到哪一步了。**唯一的事实来源**：请求侧与健康检查都读它。
 *
 * <p>为什么需要一个显式的状态对象，而不是"同步跑完了自然就绪"：同步被挪到后台之后，
 * "什么时候可以开始检索"这件事就没有别的地方可问了。三个读者各有各的问法——
 * 请求过滤器要"能不能放行"、健康检查要"要不要接流量"、排障要"卡在哪一步多久了"。
 *
 * <p><b>为什么不做成 volatile 的三个字段</b>：等待方需要的是一次性的"完成信号"，
 * 而不是轮询。轮询要么浪费 CPU，要么每次请求定时睡一下——而 {@link CountDownLatch}
 * 正好是"睡到有人叫醒或超时"。
 *
 * <p>失败也走同一个闸门：{@code markFailed} 同样放行等待方，让它们**立刻**拿到 503，
 * 而不是陪着一个已经死掉的同步干等满 30 秒。
 */
public final class KnowledgeIndexState {

    /**
     * 同步的三个阶段。
     *
     * <p>没有"未开始"这一档：这个 bean 只在配了目录时才存在（见 {@code RagAutoConfiguration}），
     * 存在即意味着有人要同步，所以初值就是 {@link #SYNCING}。
     */
    public enum Phase {
        /** 正在同步：检索可能缺文件，不能放行。 */
        SYNCING,
        /** 同步完成：放行。 */
        READY,
        /** 同步失败：进程会被 fail-fast 收掉，在此之前来的请求统一 503。 */
        FAILED
    }

    private final AtomicReference<Phase> phase = new AtomicReference<>(Phase.SYNCING);

    private final AtomicReference<KnowledgeIndexer.Stats> stats = new AtomicReference<>();

    private final AtomicReference<String> failure = new AtomicReference<>();

    /**
     * 开始跑的时刻。初值是构造时刻，但装配时会用 {@link #markStarted()} 重置——
     * 这个 bean 在容器刷新阶段就创建了，而真正开始同步要等到 runner 跑起来，
     * 两者差着好几秒的容器启动时间。不重置的话，"同步花了多久"会被系统性算大。
     */
    private volatile Instant startedAt = Instant.now();

    private volatile Instant finishedAt;

    private final CountDownLatch settled = new CountDownLatch(1);

    /**
     * 当前阶段。
     *
     * @return 阶段
     */
    public Phase phase() {
        return phase.get();
    }

    /**
     * 同步是否已经落定（成功或失败）。成功与失败都算落定：等待方都不该再等。
     *
     * @return 已落定返回 true
     */
    public boolean isSettled() {
        return settled.getCount() == 0;
    }

    /**
     * 上一次（也是唯一一次）同步的统计。失败时为 {@link Optional#empty()}。
     *
     * @return 统计
     */
    public Optional<KnowledgeIndexer.Stats> stats() {
        return Optional.ofNullable(stats.get());
    }

    /**
     * 同步完成的时刻。还没落定时为空。
     *
     * @return 完成时刻
     */
    public Optional<Instant> finishedAt() {
        return Optional.ofNullable(finishedAt);
    }

    /**
     * 索引是哪一版：{@code 阶段/段数@完成时刻}。
     *
     * <p>给 trace 用。它回答的是"这一次检索看到的是哪一版索引"——同一份代码、同一份文档，
     * 重建前后段数可能一样，只有时刻能分开；而"代码没变、答案变了"里有一半是索引换了。
     *
     * @return 形如 {@code READY/440@2026-12-02T01:40:12Z}；还没落定时段数写 {@code -}
     */
    public String identity() {
        String chunks = stats().map(result -> String.valueOf(result.chunks())).orElse("-");
        String at = finishedAt == null ? "-" : finishedAt.toString();
        return phase.get() + "/" + chunks + "@" + at;
    }

    /**
     * 失败原因。只有 {@link Phase#FAILED} 时有值。
     *
     * @return 原因
     */
    public Optional<String> failure() {
        return Optional.ofNullable(failure.get());
    }

    /**
     * 从开始等到落定的耗时；还没落定时是"已经等了多久"。健康检查用它判"卡住了"。
     *
     * @return 耗时
     */
    public Duration elapsed() {
        Instant end = finishedAt;
        return Duration.between(startedAt, end == null ? Instant.now() : end);
    }

    /**
     * 记下"开始跑了"。由 runner 在真正动手前调用。
     *
     * <p>只认第一次：并发调用不会把计时重置成半截。
     */
    public void markStarted() {
        if (phase.get() == Phase.SYNCING) {
            startedAt = Instant.now();
        }
    }

    /**
     * 同步完成。
     *
     * @param result 这次的统计
     */
    public void markReady(KnowledgeIndexer.Stats result) {
        Objects.requireNonNull(result, "result");
        this.stats.set(result);
        this.finishedAt = Instant.now();
        this.phase.set(Phase.READY);
        this.settled.countDown();
    }

    /**
     * 同步失败。同样放行等待方——让人立刻拿到 503，而不是陪着一个死掉的同步干等。
     *
     * @param reason 失败原因（异常消息）
     */
    public void markFailed(String reason) {
        this.failure.set(reason == null ? "(没有消息)" : reason);
        this.finishedAt = Instant.now();
        this.phase.set(Phase.FAILED);
        this.settled.countDown();
    }

    /**
     * 等到落定，最多等 {@code timeout}。
     *
     * <p>返回 false 有两种情形，调用方不需要区分：等到超时仍然是 {@code SYNCING}、
     * 或者是 {@code FAILED}。两种都该回 503——差别只在 {@link #failure()} 里有没有原因。
     *
     * @param timeout 最长等多久，必须为正
     * @return 落定时返回 true（成功的落定与失败的落定都算）
     * @throws InterruptedException 等待期间被中断
     */
    public boolean awaitSettled(Duration timeout) throws InterruptedException {
        Objects.requireNonNull(timeout, "timeout");
        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("等待时长必须为正：" + timeout);
        }
        return settled.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    /**
     * 是否已经可以检索。
     *
     * @return {@link Phase#READY} 时为 true
     */
    public boolean isReady() {
        return phase.get() == Phase.READY;
    }
}
