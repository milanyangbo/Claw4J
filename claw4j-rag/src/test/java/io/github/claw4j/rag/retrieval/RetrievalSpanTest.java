package io.github.claw4j.rag.retrieval;

import io.github.claw4j.domain.ContextKeys;
import io.github.claw4j.domain.principal.Principal;
import io.github.claw4j.rag.store.RagMetadata;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.retrieval.join.DocumentJoiner;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 检索 span 上那两个归因属性（ADR-0063）。
 *
 * <p>为什么单独一份：{@code KnowledgeRetrievalTest} 验的是"检索出什么"，这份验的是"这次检索
 * 在 trace 上留下了什么"。两者的先红样子完全不同——前者的错误是答错，后者的错误是**答对了但查不了**。
 */
class RetrievalSpanTest {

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
    @DisplayName("检索 span 带命中文档：出处@分数，且与提示词里的编号同一拼法")
    void spanCarriesInjectedDocuments() {
        KnowledgeRetrievalPipeline pipeline = pipeline(hits(
                scored("d1", "a.md", 1, 0.90),
                scored("d2", "b.md", 2, 0.40)), null);

        pipeline.retrieve(query("退货"));

        assertThat(attributesOf("claw4j.rag.retrieve"))
                .as("分数看得出高低，看不出「排第一的是旧版制度而不是当前合同」")
                .containsEntry("claw4j.rag.docs", "a.md 第 1 段@0.90, b.md 第 2 段@0.40");
    }

    @Test
    @DisplayName("没有出处的段落退回文档 id，不写成空串")
    void documentsWithoutCitationFallBackToId() {
        Document noPath = new Document("d9", "没有 metadata 的一段", Map.of())
                .mutate().score(0.70).build();
        KnowledgeRetrievalPipeline pipeline = pipeline(hits(noPath), null);

        pipeline.retrieve(query("退货"));

        assertThat(attributesOf("claw4j.rag.retrieve").get("claw4j.rag.docs"))
                .as("空串会被读成「这一段没有来源」，而它是有的，只是没记路径")
                .isEqualTo("d9@0.70");
    }

    @Test
    @DisplayName("检索 span 带索引身份")
    void spanCarriesIndexIdentity() {
        KnowledgeRetrievalPipeline pipeline = pipeline(hits(scored("d1", "a.md", 1, 0.9)),
                () -> "READY/440@2026-12-02T01:40:12Z");

        pipeline.retrieve(query("退货"));

        assertThat(attributesOf("claw4j.rag.retrieve"))
                .containsEntry("claw4j.rag.index", "READY/440@2026-12-02T01:40:12Z");
    }

    @Test
    @DisplayName("索引还没同步完时不写这一条，也不写 unknown")
    void absentIndexIdentityIsNotWritten() {
        KnowledgeRetrievalPipeline pipeline = pipeline(hits(scored("d1", "a.md", 1, 0.9)), () -> null);

        pipeline.retrieve(query("退货"));

        assertThat(attributesOf("claw4j.rag.retrieve"))
                .as("「没装这一层」与「装了这一层但还没好」要分得开，写 unknown 会把两者混成一档")
                .doesNotContainKey("claw4j.rag.index");
    }

    @Test
    @DisplayName("取索引身份抛错也不影响检索")
    void failingIdentitySupplierDoesNotBreakRetrieval() {
        KnowledgeRetrievalPipeline pipeline = pipeline(hits(scored("d1", "a.md", 1, 0.9)), () -> {
            throw new IllegalStateException("状态还没建好");
        });

        assertThat(pipeline.retrieve(query("退货")))
                .as("归因是旁路，不该成为检索失败的原因")
                .hasSize(1);
    }

    // ---- 夹具 ----

    private KnowledgeRetrievalPipeline pipeline(List<Document> hits,
                                                java.util.function.Supplier<String> identity) {
        HybridDocumentRetriever retriever = new HybridDocumentRetriever(
                query -> hits, null, new WeightedScoreJoiner());
        DocumentJoiner passThrough = KnowledgeRetrievalPipeline.passThroughJoiner();
        return new KnowledgeRetrievalPipeline(retriever, passThrough, null, null, 10,
                observations, null, identity);
    }

    private Map<String, String> attributesOf(String name) {
        Observation.Context context = finished.stream()
                .filter(candidate -> name.equals(candidate.getName()))
                .reduce((first, second) -> second)
                .orElseThrow(() -> new AssertionError("没有这条 observation：" + name));
        Map<String, String> attributes = new java.util.HashMap<>();
        context.getHighCardinalityKeyValues()
                .forEach(keyValue -> attributes.put(keyValue.getKey(), keyValue.getValue()));
        return attributes;
    }

    private static List<Document> hits(Document... documents) {
        return new ArrayList<>(List.of(documents));
    }

    private static Document scored(String id, String path, int ordinal, double score) {
        return new Document(id, "正文", Map.of(RagMetadata.PATH, path, RagMetadata.INDEX, ordinal))
                .mutate().score(score).build();
    }

    private static Query query(String text) {
        return new Query(text, List.of(), Map.of(ContextKeys.PRINCIPAL, new Principal("u-1")));
    }
}
