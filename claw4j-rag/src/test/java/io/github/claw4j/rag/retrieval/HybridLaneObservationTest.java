package io.github.claw4j.rag.retrieval;

import io.github.claw4j.domain.ContextKeys;
import io.github.claw4j.domain.principal.Principal;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 两路召回各自的 span（ADR-0063）。
 *
 * <p>为什么值得两条 span：融合分是 0.7×向量 + 0.3×全文，合完只剩一个数。而"向量没召回到"要改
 * 切块与 embedding，"全文把不相关的顶上来"要改权重与停用词——两种病，一张药方治不了。
 */
class HybridLaneObservationTest {

    private final List<Observation.Context> finished = new CopyOnWriteArrayList<>();

    private final ObservationRegistry observations = ObservationRegistry.create();

    {
        observations.observationConfig().observationHandler(new ObservationHandler<Observation.Context>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return true;
            }

            @Override
            public void onStop(Observation.Context context) {
                finished.add(context);
            }
        });
    }

    @Test
    @DisplayName("两路各一条 span，条数与首条分数各记各的")
    void eachLaneGetsItsOwnSpan() {
        HybridDocumentRetriever retriever = new HybridDocumentRetriever(
                query -> List.of(doc("v1", 0.90), doc("v2", 0.60)),
                query -> List.of(doc("k1", 5.0), doc("k2", 3.0), doc("k3", 1.0)),
                new WeightedScoreJoiner(), observations);

        retriever.retrieve(query("退货"));

        assertThat(attributesOf("claw4j.rag.lane.vector"))
                .containsEntry("claw4j.rag.lane.hits", "2")
                .containsEntry("claw4j.rag.lane.failed", "false")
                .containsEntry("claw4j.rag.lane.top_score", "0.9000");
        assertThat(attributesOf("claw4j.rag.lane.keyword"))
                .as("全文那一路的分数是命中词项数，不是余弦——两路的刻度不同，span 上分开才看得清")
                .containsEntry("claw4j.rag.lane.hits", "3")
                .containsEntry("claw4j.rag.lane.top_score", "5.0000");
    }

    @Test
    @DisplayName("一路挂了：span 照样有，标 failed，另一路照常")
    void failedLaneIsMarkedNotDropped() {
        HybridDocumentRetriever retriever = new HybridDocumentRetriever(
                query -> List.of(doc("v1", 0.90)),
                query -> {
                    throw new IllegalStateException("bm25 索引不在");
                },
                new WeightedScoreJoiner(), observations);

        List<Document> fused = retriever.retrieve(query("退货"));

        assertThat(fused).hasSize(1);
        assertThat(attributesOf("claw4j.rag.lane.keyword"))
                .as("只留一行 WARN 的话，trace 上这一路是空白，读起来与「返回 0 条」一模一样")
                .containsEntry("claw4j.rag.lane.failed", "true")
                .containsEntry("claw4j.rag.lane.hits", "0");
        assertThat(attributesOf("claw4j.rag.lane.vector"))
                .containsEntry("claw4j.rag.lane.failed", "false");
    }

    @Test
    @DisplayName("没开混合检索：只有向量那一条，不建空的全文 span")
    void singleLaneDeploymentHasOneSpan() {
        HybridDocumentRetriever retriever = new HybridDocumentRetriever(
                query -> List.of(doc("v1", 0.90)), null, new WeightedScoreJoiner(), observations);

        retriever.retrieve(query("退货"));

        assertThat(finished).extracting(Observation.Context::getName)
                .as("凭空多一条 hits=0 的全文 span，看起来就像「全文没召回到」")
                .containsExactly("claw4j.rag.lane.vector");
    }

    @Test
    @DisplayName("NOOP 注册表下结果不变")
    void noopRegistryKeepsFusedResults() {
        HybridDocumentRetriever retriever = new HybridDocumentRetriever(
                query -> List.of(doc("v1", 0.90)),
                query -> List.of(doc("k1", 5.0)),
                new WeightedScoreJoiner());

        assertThat(retriever.retrieve(query("退货")))
                .as("观测是旁路：不装它的时候，融合顺序与条数一个字都不该变")
                .extracting(Document::getId)
                .containsExactly("v1", "k1");
        assertThat(finished).isEmpty();
    }

    @Test
    @DisplayName("两路都挂：仍然抛，观测没有把失败吞掉")
    void bothLanesFailingStillThrows() {
        AtomicInteger attempts = new AtomicInteger();
        HybridDocumentRetriever retriever = new HybridDocumentRetriever(
                query -> {
                    attempts.incrementAndGet();
                    throw new IllegalStateException("向量端点不通");
                },
                query -> {
                    attempts.incrementAndGet();
                    throw new IllegalStateException("全文索引不在");
                },
                new WeightedScoreJoiner(), observations);

        assertThatThrownBy(() -> retriever.retrieve(query("退货")))
                .as("包一层 observation 之后异常被吞，这一轮会被当成「零命中」照常回答")
                .isInstanceOf(IllegalStateException.class);
        assertThat(attempts).hasValue(2);
    }

    // ---- 夹具 ----

    private Map<String, String> attributesOf(String name) {
        Observation.Context context = finished.stream()
                .filter(candidate -> name.equals(candidate.getName()))
                .reduce((first, second) -> second)
                .orElseThrow(() -> new AssertionError("没有这条 observation：" + name
                        + "，实际有 " + finished.stream().map(Observation.Context::getName).toList()));
        Map<String, String> attributes = new HashMap<>();
        context.getHighCardinalityKeyValues()
                .forEach(keyValue -> attributes.put(keyValue.getKey(), keyValue.getValue()));
        return attributes;
    }

    private static Document doc(String id, double score) {
        return new Document(id, id + " 的正文", Map.of()).mutate().score(score).build();
    }

    private static Query query(String text) {
        return new Query(text, List.of(), Map.of(ContextKeys.PRINCIPAL, new Principal("u-1")));
    }
}
