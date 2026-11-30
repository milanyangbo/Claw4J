package io.github.claw4j.app;

import tools.jackson.databind.ObjectMapper;
import io.github.claw4j.rag.config.RagProperties;
import io.github.claw4j.rag.index.KnowledgeIndexer;
import io.github.claw4j.rag.index.KnowledgeIndexState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;
import org.springframework.http.HttpHeaders;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 未就绪这道门：请求等多久、等不到回什么、探针怎么说。
 *
 * <p>不用 {@code MockMvc}：这一层只依赖 servlet 三件套，{@link MockFilterChain} 就够，
 * 起一个 MVC 上下文只会让"这条过滤器的判断"被别的东西盖住。
 */
class KnowledgeReadinessTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    @DisplayName("未就绪时请求挂住，索引就绪后正常放行")
    void requestWaitsUntilIndexReady() throws Exception {
        KnowledgeIndexState state = new KnowledgeIndexState();
        // 200 毫秒后才就绪：模拟"重启时索引基本没变、只差最后几份"的常见情形。
        CompletableFuture.delayedExecutor(200, TimeUnit.MILLISECONDS)
                .execute(() -> state.markReady(new KnowledgeIndexer.Stats(1, 0, 0, 3)));

        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter(state, props("wait", Duration.ofSeconds(5))).doFilter(request("/api/chat"), response, chain);

        assertThat(chain.getRequest())
                .as("等到了就该把请求交给后面，不能吞掉")
                .isNotNull();
        assertThat(response.getStatus()).as("没有理由给它写状态码").isEqualTo(200);
    }

    @Test
    @DisplayName("等不到就回 503 且带 Retry-After：告诉客户端等一会儿再来，不是原样重试")
    void notReadyInTimeIs503WithRetryAfter() throws Exception {
        KnowledgeIndexState state = new KnowledgeIndexState();
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter(state, props("wait", Duration.ofMillis(80))).doFilter(request("/api/chat"), response, chain);

        assertThat(chain.getRequest()).as("没就绪就不该往后走").isNull();
        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getHeader(HttpHeaders.RETRY_AFTER)).isEqualTo("5");
        assertThat(response.getContentAsString()).contains("知识库正在同步");
    }

    @Test
    @DisplayName("同步失败时不谎称“正在同步”，而是把原因给出来")
    void failureReasonIsReportedInsteadOfSyncing() throws Exception {
        KnowledgeIndexState state = new KnowledgeIndexState();
        state.markFailed("embedding 接口 401");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter(state, props("wait", Duration.ofSeconds(5))).doFilter(request("/api/chat"), response, new MockFilterChain());

        assertThat(response.getStatus()).as("失败也是没就绪，同样 503").isEqualTo(503);
        assertThat(response.getContentAsString()).contains("embedding 接口 401");
    }

    @Test
    @DisplayName("正文之外不该被拦：审计、审批、会话接口在同步期间仍可用")
    void otherPathsAreNotGated() throws Exception {
        KnowledgeIndexState state = new KnowledgeIndexState();
        MockFilterChain chain = new MockFilterChain();

        filter(state, props("wait", Duration.ofSeconds(5))).doFilter(request("/api/audit"), new MockHttpServletResponse(), chain);

        assertThat(chain.getRequest()).as("排障接口被拦才是最糟的").isNotNull();
    }

    @Test
    @DisplayName("探针：同步中报 OUT_OF_SERVICE、就绪报 UP、失败报 DOWN")
    void healthMapsEachPhase() {
        KnowledgeIndexState state = new KnowledgeIndexState();
        KnowledgeIndexHealthIndicator indicator = new KnowledgeIndexHealthIndicator(provider(state));

        assertThat(indicator.health().getStatus())
                .as("同步中不是 DOWN：DOWN 会被看成故障并触发重启，而重启只会从头再同步一遍")
                .isEqualTo(Status.OUT_OF_SERVICE);

        state.markReady(new KnowledgeIndexer.Stats(111, 0, 0, 440));
        Health ready = indicator.health();
        assertThat(ready.getStatus()).isEqualTo(Status.UP);
        assertThat(ready.getDetails().get("stats")).asString().contains("111");

        state.markFailed("目录不存在");
        Health failed = indicator.health();
        assertThat(failed.getStatus()).isEqualTo(Status.DOWN);
        assertThat(failed.getDetails().get("reason")).isEqualTo("目录不存在");
    }

    private static KnowledgeReadinessFilter filter(KnowledgeIndexState state, RagProperties props) {
        return new KnowledgeReadinessFilter(provider(state), provider(props), JSON);
    }

    private static RagProperties props(String onNotReady, Duration timeout) {
        return new RagProperties(null, null, null, null, null, null, null, null, null, null,
                new RagProperties.Sync("background", onNotReady, timeout));
    }

    private static MockHttpServletRequest request(String path) {
        return new MockHttpServletRequest("POST", path);
    }

    /** 只实现 {@code getIfAvailable} 的提供者：这些用例只走这一条取值路径。 */
    private static <T> ObjectProvider<T> provider(T value) {
        return new ObjectProvider<>() {

            @Override
            public T getObject(Object... args) {
                return value;
            }

            @Override
            public T getIfAvailable() {
                return value;
            }
        };
    }
}
