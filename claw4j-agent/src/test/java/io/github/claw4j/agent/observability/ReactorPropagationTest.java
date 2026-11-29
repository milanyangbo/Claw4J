package io.github.claw4j.agent.observability;

import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.Tracer;
import io.opentelemetry.context.Scope;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.util.Collection;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * reactor 链上的上下文传播（票 12 / ADR-0044）：用官方 {@code opentelemetry-reactor-3.1}，
 * 不自己装配 accessor。
 *
 * <p>测的是「注册之后跨线程还连着、注销之后回到断开」这两件事。库本身好不好不用在这里证明，
 * 要证明的是**我们的装配点真的接上了、也真的撤干净了**。
 */
class ReactorPropagationTest {

    @Test
    @DisplayName("注册后：boundedElastic 上新建的 span 仍挂回父 span（票 12 / ADR-0044）")
    void spanOnBoundedElasticKeepsParent() {
        Fixture fixture = new Fixture();
        try (ObservabilityAutoConfiguration.ReactorContextPropagation hook =
                     new ObservabilityAutoConfiguration.ReactorContextPropagation()) {
            fixture.crossThreads("kept");

            SpanData parent = fixture.find("parent-kept");
            SpanData child = fixture.find("child-kept");
            assertThat(child.getTraceId())
                    .as("子 span 必须在同一条 trace 上；不同就是又断成了两条根")
                    .isEqualTo(parent.getTraceId());
            assertThat(child.getParentSpanId())
                    .as("parent 指向父 span，Langfuse / Jaeger 才画得出树")
                    .isEqualTo(parent.getSpanId());
        }
        finally {
            fixture.close();
        }
    }

    @Test
    @DisplayName("注销后：回到断开状态，全局 hook 不会留给同一 JVM 的其他人（票 12）")
    void resetRestoresBrokenPropagation() {
        Fixture fixture = new Fixture();
        try {
            // 先注册再立刻关闭：模拟容器起过又停掉，剩下的应该是「没装」的状态。
            new ObservabilityAutoConfiguration.ReactorContextPropagation().close();

            fixture.crossThreads("reset");

            SpanData parent = fixture.find("parent-reset");
            SpanData child = fixture.find("child-reset");
            assertThat(child.getTraceId())
                    .as("resetOnEachOperator 没生效的话，hook 会一直留着——同一 JVM 里别的 reactor 链都被多包一层")
                    .isNotEqualTo(parent.getTraceId());
        }
        finally {
            fixture.close();
        }
    }

    /** 一套最小的导出口：只收进内存，不连任何后端。 */
    private static final class Fixture {

        private final List<SpanData> spans = new CopyOnWriteArrayList<>();

        private final SdkTracerProvider provider;

        private final Tracer tracer;

        Fixture() {
            this.provider = SdkTracerProvider.builder()
                    .addSpanProcessor(SimpleSpanProcessor.create(new SpanExporter() {

                        @Override
                        public CompletableResultCode export(Collection<SpanData> batch) {
                            spans.addAll(batch);
                            return CompletableResultCode.ofSuccess();
                        }

                        @Override
                        public CompletableResultCode flush() {
                            return CompletableResultCode.ofSuccess();
                        }

                        @Override
                        public CompletableResultCode shutdown() {
                            return CompletableResultCode.ofSuccess();
                        }
                    }))
                    .build();
            this.tracer = provider.get("test");
        }

        /** 父 span 在当前线程，子 span 在 boundedElastic 上建——正是流式与工具异步走的那条路。 */
        void crossThreads(String tag) {
            Span parent = tracer.spanBuilder("parent-" + tag).startSpan();
            try (Scope ignored = parent.makeCurrent()) {
                Mono.fromCallable(() -> {
                    Span child = tracer.spanBuilder("child-" + tag).startSpan();
                    child.end();
                    return "ok";
                }).subscribeOn(Schedulers.boundedElastic()).block();
            }
            finally {
                parent.end();
            }
            provider.forceFlush().join(5, TimeUnit.SECONDS);
        }

        SpanData find(String name) {
            return spans.stream()
                    .filter(s -> s.getName().equals(name))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("没抓到 span: " + name + "，实际有 " + spans));
        }

        void close() {
            provider.close();
        }
    }
}
