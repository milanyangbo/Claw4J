package io.github.claw4j.rag.index;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 同步状态机。三个读者都靠它做判断，所以它的"落定"语义必须钉住：
 * <b>成功与失败都算落定</b>——等待方不该陪着一个已经死掉的同步干等。
 */
class KnowledgeSyncStateTest {

    @Test
    @DisplayName("初值是 SYNCING，标记完成后 READY 并带上统计")
    void startsSyncingAndBecomesReady() {
        KnowledgeIndexState state = new KnowledgeIndexState();

        assertThat(state.phase()).isEqualTo(KnowledgeIndexState.Phase.SYNCING);
        assertThat(state.isReady()).as("还没同步完，不能放行").isFalse();
        assertThat(state.isSettled()).isFalse();

        state.markReady(new KnowledgeIndexer.Stats(111, 0, 0, 440));

        assertThat(state.phase()).isEqualTo(KnowledgeIndexState.Phase.READY);
        assertThat(state.isReady()).isTrue();
        assertThat(state.stats()).contains(new KnowledgeIndexer.Stats(111, 0, 0, 440));
        assertThat(state.failure()).isEmpty();
    }

    @Test
    @DisplayName("一直不就绪时等待会超时返回 false：请求侧据此回 503，而不是无限挂住")
    void awaitTimesOutWhenNeverReady() throws Exception {
        KnowledgeIndexState state = new KnowledgeIndexState();

        long began = System.nanoTime();
        boolean settled = state.awaitSettled(Duration.ofMillis(80));
        long waitedMillis = (System.nanoTime() - began) / 1_000_000;

        assertThat(settled).as("没人叫醒它，就该老老实实返回 false").isFalse();
        assertThat(waitedMillis).as("要真的等过，不能立刻返回").isGreaterThanOrEqualTo(70);
        assertThat(state.isReady()).isFalse();
    }

    @Test
    @DisplayName("失败也放行等待方，并留下原因：让人立刻拿到 503，而不是陪一个死掉的同步干等")
    void failureIsRecordedWithReason() throws Exception {
        KnowledgeIndexState state = new KnowledgeIndexState();

        state.markFailed("embedding 接口 401");

        assertThat(state.awaitSettled(Duration.ofSeconds(1)))
                .as("失败也算落定——等待方该立刻醒")
                .isTrue();
        assertThat(state.phase()).isEqualTo(KnowledgeIndexState.Phase.FAILED);
        assertThat(state.failure()).contains("embedding 接口 401");
        assertThat(state.isReady()).isFalse();
        assertThat(state.stats()).as("没成完就没有统计，不拿 0 冒充").isEmpty();
    }
}
