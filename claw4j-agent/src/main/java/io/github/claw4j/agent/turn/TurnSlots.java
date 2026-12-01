package io.github.claw4j.agent.turn;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 整机同时在跑的轮数上限（ADR-0059）。
 *
 * <p>已有的两道闸都不管这件事：{@link ConversationLane} 的粒度是<b>一段对话</b>（同一个人串行），
 * 通道那边的线程池管的是<b>线程</b>，而且只覆盖 HTTP 这一条路——飞书、Slack、定时任务各走各的
 * 线程。于是"同时在跑多少轮"从来没有答案，而每一轮都在调模型（按 token 计费）。
 *
 * <p>满了就拒，不排队：排队会把"过载"变成"超时"，而超时更难解释——用户看到的是"转圈很久然后
 * 失败"，运维看到的是"model.duration 变长"。立刻回一句"有点忙"，两头都清楚。
 *
 * <p><b>位子要在会话锁之外拿</b>（见 {@code ChatClientAgentPort}）：先拿全局位、再进会话锁。
 * 反过来的话，一群人在会话锁上排队时会把全局位占满，等于把"排队"变成了"占坑"。
 */
public final class TurnSlots {

    /** 拒绝计数。标签只有一个 {@code reason}，值有两个：{@code concurrency} 与 {@code quota}。 */
    public static final String REJECTED = "claw4j.turn.rejected";

    /**
     * 信号量；{@code null} 表示不限。
     *
     * <p>不限时不用一个"很大"的信号量顶替：那样既多一次 CAS，也会在 {@link #inFlight()} 上报出一个
     * 假的上限——"从来没拒过"与"上限很大所以没拒过"是两件事。
     */
    private final Semaphore permits;

    /** 正在跑的轮数。不限时也要有数：排查时问的第一个问题就是"当时到底几轮在跑"。 */
    private final AtomicInteger running = new AtomicInteger();

    private final MeterRegistry registry;

    /**
     * @param max 同时最多几轮；{@code <= 0} 表示不限
     * @param registry 指标出口，可为 null（测试与裁剪部署）
     */
    public TurnSlots(int max, MeterRegistry registry) {
        this.permits = max > 0 ? new Semaphore(max) : null;
        this.registry = registry;
    }

    /**
     * 占一个位子。
     *
     * <p><b>拿到之后必须还</b>，异常路径也要还——调用方用 try/finally 保证。
     *
     * @return true 表示可以开跑；false 表示满了，调用方回一句"有点忙"
     */
    public boolean tryEnter() {
        if (permits != null && !permits.tryAcquire()) {
            rejected();
            return false;
        }
        running.incrementAndGet();
        return true;
    }

    /** 还一个位子。只有 {@link #tryEnter()} 返回 true 的那一次才该调它。 */
    public void exit() {
        if (permits != null) {
            permits.release();
        }
        running.decrementAndGet();
    }

    /**
     * 现在有几轮在跑。
     *
     * @return 已经占用的位子数
     */
    public int inFlight() {
        return running.get();
    }

    private void rejected() {
        if (registry == null) {
            return;
        }
        Counter.builder(REJECTED)
                .description("被上限挡下的轮数")
                .tag("reason", "concurrency")
                .register(registry)
                .increment();
    }
}
