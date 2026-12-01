package io.github.claw4j.agent.turn;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 全局并发位（ADR-0059）。
 *
 * <p>这里守的是"位子会不会漏还"：漏一个，跑到第 N 次之后整机就全回"有点忙"，而日志里
 * 一条异常都没有——那是最难查的一种。
 */
class TurnSlotsTest {

    @Test
    @DisplayName("位子满了直接拒绝，不阻塞")
    void fullSlotsAreRejectedWithoutWaiting() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        TurnSlots slots = new TurnSlots(1, registry);

        assertThat(slots.tryEnter()).isTrue();
        assertThat(slots.tryEnter())
                .as("第二个必须当场拒：阻塞会把过载变成超时，而超时更难解释")
                .isFalse();
        assertThat(registry.get(TurnSlots.REJECTED).tag("reason", "concurrency").counter().count())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("一轮结束位子必须还回去：异常路径也一样")
    void slotIsReleasedWhenTheWorkFails() {
        TurnSlots slots = new TurnSlots(1, null);
        assertThat(slots.tryEnter()).isTrue();
        try {
            throw new IllegalStateException("模型挂了");
        }
        catch (IllegalStateException expected) {
            // 真实调用方在 finally 里还位子，这里照抄那个形状。
        }
        finally {
            slots.exit();
        }

        assertThat(slots.tryEnter())
                .as("漏还一个位，跑够 N 次之后整机全忙，而且没有任何异常留下")
                .isTrue();
        slots.exit();
    }

    @Test
    @DisplayName("配 0 就是不限：从不拒绝")
    void unlimitedNeverBlocks() {
        TurnSlots slots = new TurnSlots(0, null);

        for (int i = 0; i < 50; i++) {
            assertThat(slots.tryEnter()).isTrue();
        }
        assertThat(slots.inFlight()).isEqualTo(50);

        for (int i = 0; i < 50; i++) {
            slots.exit();
        }
        assertThat(slots.inFlight()).isZero();
    }

    @Test
    @DisplayName("同时在跑的数量看得见")
    void inFlightFollowsEnterAndExit() {
        TurnSlots slots = new TurnSlots(2, null);

        slots.tryEnter();
        slots.tryEnter();

        assertThat(slots.inFlight()).isEqualTo(2);

        slots.exit();
        assertThat(slots.inFlight()).isEqualTo(1);
    }

    @Test
    @DisplayName("并发抢位：恰好 N 个进得去，其余当场被拒")
    void exactlyTheLimitGetsIn() throws Exception {
        TurnSlots slots = new TurnSlots(3, null);
        CountDownLatch ready = new CountDownLatch(10);
        CountDownLatch go = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(10);
        AtomicInteger entered = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(10);
        try {
            for (int i = 0; i < 10; i++) {
                pool.execute(() -> {
                    ready.countDown();
                    try {
                        go.await();
                        if (slots.tryEnter()) {
                            entered.incrementAndGet();
                        }
                    }
                    catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                    finally {
                        done.countDown();
                    }
                });
            }
            ready.await();
            go.countDown();
            assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
        }
        finally {
            pool.shutdownNow();
        }

        assertThat(entered.get())
                .as("信号量的价值就是这个数：多进去一个，上限就不成立")
                .isEqualTo(3);
    }
}
