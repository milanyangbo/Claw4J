package io.github.claw4j.rag.postprocess;

import com.sun.net.httpserver.HttpServer;
import io.github.claw4j.domain.ContextKeys;
import io.github.claw4j.domain.principal.Principal;
import io.github.claw4j.rag.RagAutoConfiguration;
import io.github.claw4j.rag.config.RagProperties;
import io.github.claw4j.rag.index.KnowledgeIndexer;
import io.github.claw4j.rag.retrieval.HybridDocumentRetriever;
import io.github.claw4j.rag.retrieval.KnowledgeHitKind;
import io.github.claw4j.rag.retrieval.KnowledgeRetrievalPipeline;
import io.github.claw4j.rag.retrieval.WeightedScoreJoiner;
import io.github.claw4j.rag.store.RagMetadata;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.rag.Query;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.json.JsonMapper;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/**
 * 重排分写回与按分剔除（ADR-0060）。
 *
 * <p>这里的判据全部围绕一件事：**剔与不剔的唯一依据是"重排服务这次有没有给分"**。
 * 端点在真实部署里会 500、会超时、会少回几条，那几种时刻若还照剔，就是把融合分（0.7×余弦 +
 * 0.3×命中次数）拿去撞重排分的阈值——症状是每次接口抖动，检索结果整批消失。
 *
 * <p>分数特意做成"融合分与重排分相反"：d3 的融合分最高（0.9）、重排分最低（0.2）。
 * 这样任何一处拿错分数都会让断言翻过来。
 */
class RerankScoreCutTest {

    private static final String DIGEST = "b".repeat(64);

    @Test
    @DisplayName("低于阈值的段落被剔掉，顺序沿用重排给的顺序")
    void dropsDocumentsBelowTheThreshold() throws Exception {
        try (Stub endpoint = new Stub(scores("""
                {"index":0,"relevance_score":0.90},
                {"index":1,"relevance_score":0.50},
                {"index":2,"relevance_score":0.20}"""))) {
            List<Document> pool = List.of(
                    scored("d1", 0.20), scored("d2", 0.50), scored("d3", 0.90));

            List<Document> kept = endpoint.reranker(0.40).process(query(), pool);

            assertThat(kept).extracting(Document::getId)
                    .as("d3 的融合分最高，重排分却最低：留下的是重排说了算的两条")
                    .containsExactly("d1", "d2");
        }
    }

    @Test
    @DisplayName("分数写回的是重排分，不是融合分")
    void writesRerankScoreBack() throws Exception {
        // 端点按分数降序回，这里照着真实形状造：results 的顺序就是名次，客户端不重排第二遍。
        try (Stub endpoint = new Stub(scores("""
                {"index":1,"relevance_score":0.77},
                {"index":0,"relevance_score":0.33}"""))) {
            List<Document> pool = List.of(scored("d1", 0.90), scored("d2", 0.10));

            List<Document> ranked = endpoint.reranker(0.0).process(query(), pool);

            assertThat(ranked).extracting(Document::getId).containsExactly("d2", "d1");
            assertThat(ranked.getFirst().getScore())
                    .as("写回之后下游判的都是重排分；不写回的话 low-score-floor 一直在量融合分")
                    .isEqualTo(0.77);
            assertThat(ranked.get(1).getScore()).isEqualTo(0.33);
        }
    }

    @Test
    @DisplayName("重排服务失败就让这一轮失败，不静默降级")
    void failedRerankFailsTheTurn() throws Exception {
        try (Stub endpoint = new Stub("boom", 500)) {
            List<Document> pool = List.of(scored("d1", 0.90), scored("d2", 0.50), scored("d3", 0.20));

            assertThatThrownBy(() -> endpoint.reranker(0.95).process(query(), pool))
                    .as("端点挂了还照常回答，等于同一份部署在抖动时悄悄换了检索质量")
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("重排失败")
                    .hasMessageContaining("500");
        }
    }

    @Test
    @DisplayName("配了 fallback 才允许静默降级：退回原顺序，不写回、不剔")
    void fallbackKeepsEverything() throws Exception {
        try (Stub endpoint = new Stub("boom", 500)) {
            List<Document> pool = List.of(scored("d1", 0.90), scored("d2", 0.50), scored("d3", 0.20));

            List<Document> kept = endpoint.fallbackReranker(0.95).process(query(), pool);

            assertThat(kept).extracting(Document::getId)
                    .as("没重排过就不能剔：手上的分数是融合分，撞不了重排分的阈值")
                    .containsExactly("d1", "d2", "d3");
            assertThat(kept).extracting(Document::getScore)
                    .as("也不该改写分数，否则下游以为这是重排分")
                    .containsExactly(0.90, 0.50, 0.20);
        }
    }

    @Test
    @DisplayName("运行期取不到凭据：当失败处理，不静默跳过")
    void missingCredentialAtRuntimeFails() throws Exception {
        try (Stub endpoint = new Stub(scores("""
                {"index":0,"relevance_score":0.9},
                {"index":1,"relevance_score":0.9}"""))) {
            List<Document> pool = List.of(scored("d1", 0.90), scored("d2", 0.80));

            // 装配时探过一次，能走到运行期还取不到，只可能是轮换窗口 / 属性被改 / 密钥被吊销。
            // 那不是"这个部署没开重排"，是故障。
            assertThatThrownBy(() -> endpoint.rerankerWithoutCredential(0.5).process(query(), pool))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("重排凭据");
        }
    }

    @Test
    @DisplayName("服务没点到的候选保留：没有分就没有依据说它不相关")
    void unscoredCandidatesSurvive() throws Exception {
        try (Stub endpoint = new Stub(scores("""
                {"index":0,"relevance_score":0.91}"""))) {
            // 第二条的融合分 0.10 低于阈值 0.50，但服务没给它打分。
            List<Document> pool = List.of(scored("d1", 0.40), scored("d2", 0.10));

            List<Document> kept = endpoint.reranker(0.50).process(query(), pool);

            assertThat(kept).extracting(Document::getId)
                    .as("把融合分当重排分去比，这条会被误剔")
                    .containsExactly("d1", "d2");
        }
    }

    @Test
    @DisplayName("阈值 0 一段都不剔，默认值就是个关掉的开关")
    void zeroThresholdKeepsEverything() throws Exception {
        try (Stub endpoint = new Stub(scores("""
                {"index":0,"relevance_score":0.02},
                {"index":1,"relevance_score":0.01}"""))) {
            List<Document> pool = List.of(scored("d1", 0.90), scored("d2", 0.80));

            assertThat(endpoint.reranker(0.0).process(query(), pool))
                    .as("默认不剔：阈值只能按部署调，给个非零默认就是在新尺子上画刻度")
                    .hasSize(2);
        }
    }

    @Test
    @DisplayName("全低于阈值时返回空：零命中这一档从此可达")
    void cuttingEverythingYieldsEmpty() throws Exception {
        try (Stub endpoint = new Stub(scores("""
                {"index":0,"relevance_score":0.10},
                {"index":1,"relevance_score":0.05}"""))) {
            List<Document> pool = List.of(scored("d1", 0.90), scored("d2", 0.80));

            assertThat(endpoint.reranker(0.95).process(query(), pool))
                    .as("剔空不等于「没召回」：池子有两条，只是都不够相关")
                    .isEmpty();
        }
    }

    @Test
    @DisplayName("阈值越界在绑定期就抛，不夹成 1.0")
    void invalidThresholdFailsAtStartup() {
        assertThatThrownBy(() -> new RagProperties.Rerank(null, null, null, null, null, null, 1.5, null))
                .as(">1 会剔光每一段，症状与「文档没写」一模一样")
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("min-score");
        assertThatThrownBy(() -> new RagProperties.Rerank(null, null, null, null, null, null, -0.1, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("失败策略拼错也启动失败：静默回落成 fail 会让人以为配的是 fallback")
    void invalidFailureModeFailsAtStartup() {
        assertThatThrownBy(() -> new RagProperties.Rerank(null, null, null, null, null, null, null, "fallbak"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("on-failure");
        assertThat(new RagProperties.Rerank(null, null, null, null, null, null, null, null).failFast())
                .as("默认是 fail：静默降级要显式选")
                .isTrue();
        assertThat(new RagProperties.Rerank(null, null, null, null, null, null, null, "fallback").failFast())
                .isFalse();
    }

    @Test
    @DisplayName("剔空之后这一轮判 NONE，注入数记 0")
    void emptyAfterCutLandsInNone() throws Exception {
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        List<Document> pool = List.of(scored("d1", 0.90), scored("d2", 0.80));

        try (Stub endpoint = new Stub(scores("""
                {"index":0,"relevance_score":0.10},
                {"index":1,"relevance_score":0.05}"""))) {
            KnowledgeRetrievalPipeline pipeline = new KnowledgeRetrievalPipeline(
                    new HybridDocumentRetriever(q -> pool, null, new WeightedScoreJoiner()),
                    new WeightedScoreJoiner(), endpoint.reranker(0.95), null, 5,
                    ObservationRegistry.NOOP, meters);

            List<Document> injected = pipeline.retrieve(query());

            assertThat(injected).as("剔空就是剔空，链路不该回填").isEmpty();
            assertThat(KnowledgeHitKind.of(injected, null))
                    .as("落到 NONE 档，模型才会被要求说「无法核实」").isEqualTo(KnowledgeHitKind.NONE);
            assertThat(meters.get("claw4j.rag.injected").summary().totalAmount()).isZero();
            assertThat(meters.find("claw4j.rag.empty_recall").counter())
                    .as("池子非空，所以不是空召回——两者分开才看得出是阈值配高了").isNull();
        }
    }

    @Test
    @DisplayName("开着重排却没有凭据：启动就失败，不是每轮静默不排")
    void rerankEnabledWithoutCredentialFailsAtStartup(@TempDir Path docs) throws IOException {
        Files.writeString(docs.resolve("a.md"), "# 退货\n\n华东区 7 天无理由退货。");

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(RagAutoConfiguration.class))
                .withBean(DataSource.class, () -> mock(DataSource.class))
                .withBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class))
                .withBean(EmbeddingModel.class, () -> mock(EmbeddingModel.class))
                .withBean(VectorStore.class, () -> mock(VectorStore.class))
                .withPropertyValues("claw4j.rag.enabled=true", "claw4j.rag.directory=" + docs,
                        "claw4j.rag.rerank.api-key=secret:no_such_secret")
                .run(context -> {
                    Throwable failure = context.getStartupFailure();
                    assertThat(failure)
                            .as("重排默认开着：凭据取不到就是配置错，不能等第一次提问才暴露")
                            .isNotNull();
                    Throwable root = failure;
                    while (root.getCause() != null) {
                        root = root.getCause();
                    }
                    assertThat(root).hasMessageContaining("NO_SUCH_SECRET");
                    assertThat(root).hasMessageContaining("claw4j.rag.rerank.api-key");
                });
    }

    @Test
    @DisplayName("默认阈值不是 0，且落在行业默认区间里")
    void defaultThresholdActuallyCuts() {
        assertThat(new RagProperties.Rerank(null, null, null, null, null, null, null, null).minScore())
                .as("默认 0 的话，政策题照样注入几段沾边不相关的段落，零命中永远不可达")
                .isGreaterThan(0.0);
        assertThat(new RagProperties.Rerank(null, null, null, null, null, null, null, null).minScore())
                .as("来源要可核：Cohere Rerank 5 公布的跨域默认区间是 0.47–0.53，"
                        + "默认值必须落在里面，而不是拍一个数")
                .isBetween(0.47, 0.53);
        assertThat(new RagProperties.Rerank(null, null, null, null, null, null, 0.0, null).minScore())
                .as("显式配 0 仍然是「关掉剔除」的开关")
                .isZero();
    }

    // ---- 夹具 ----

    /** 三条都会回；拼 responses 时只给需要的那些。 */
    private static String scores(String results) {
        return "{\"object\":\"list\",\"id\":\"req-1\",\"model\":\"qwen3-rerank\","
                + "\"usage\":{\"total_tokens\":9},\"results\":[" + results + "]}";
    }

    private static Document scored(String id, double fusionScore) {
        return new Document(id, "内容 " + id, RagMetadata.of("returns/" + id + ".md",
                KnowledgeIndexer.SOURCE_KIND, "1", DIGEST, null)).mutate().score(fusionScore).build();
    }

    private static Query query() {
        return new Query("退货", List.of(), Map.of(ContextKeys.PRINCIPAL, new Principal("u-1")));
    }

    /** 最小的 rerank 端点：一次只回一份固定响应。 */
    private static final class Stub implements AutoCloseable {

        private final HttpServer server;

        private final String body;

        private final int status;

        Stub(String body) throws IOException {
            this(body, 200);
        }

        Stub(String body, int status) throws IOException {
            this.body = body;
            this.status = status;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/reranks", exchange -> {
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, bytes.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
            });
            server.start();
        }

        RerankDocumentPostProcessor reranker(double minScore) {
            return reranker(minScore, true, "test-key");
        }

        RerankDocumentPostProcessor fallbackReranker(double minScore) {
            return reranker(minScore, false, "test-key");
        }

        /** 没配凭据的部署：重排默认开着，但 key 是空的。 */
        RerankDocumentPostProcessor rerankerWithoutCredential(double minScore) {
            return reranker(minScore, true, "");
        }

        private RerankDocumentPostProcessor reranker(double minScore, boolean failFast, String key) {
            return new RerankDocumentPostProcessor(
                    HttpClient.newHttpClient(), JsonMapper.builder().build(),
                    new RerankDocumentPostProcessor.Settings(
                            "http://127.0.0.1:" + server.getAddress().getPort() + "/reranks",
                            "qwen3-rerank", Duration.ofSeconds(2), 20, minScore, failFast),
                    () -> key);
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }
}
