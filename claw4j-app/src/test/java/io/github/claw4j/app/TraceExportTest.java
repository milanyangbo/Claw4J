package io.github.claw4j.app;

import com.sun.net.httpserver.HttpServer;
import io.github.claw4j.agent.observability.ObservabilityProperties;
import io.github.claw4j.agent.observability.ObservabilityAutoConfiguration;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * trace 真的导出去（P14）：起一个假的 OTLP collector（JDK 自带的 {@link HttpServer}），
 * 让它收 {@code /v1/traces}，断言收到了、内容不是空的、Content-Type 对、该 flush 的都 flush 了。
 *
 * <p>放在 app 而不是 agent：agent 的 {@code ObservabilityTest} 验的是层级、属性、默认不导，
 * 用的是进程内的内存 exporter；这里验的是真的走一遍 HTTP，exporter 的地址与路径、Content-Type、
 * 关闭前的 flush。前者回答画得对不对，后者回答送不送得出去。
 *
 * <p>不解析 protobuf：本地没有解析器，也不该为一个测试引一个。span 名在载荷里是原样出现的
 * UTF-8 字段值，所以数某个名字在 body 里出现了几次，等价于收到了几个 span，前提是名字唯一
 * 且不被压缩。
 *
 * <p>判据是收端收到了什么，不是没抛异常：导出的失败姿势恰恰是不抛，Batch 队列满了丢、
 * collector 不可达时重试到超时，两种都只留一条日志。
 */
class TraceExportTest {

    /** 一次上送：路径、Content-Type、Authorization、原样的 body。 */
    private record Received(String path, String contentType, String authorization, byte[] body) {
    }

    private final List<Received> received = new CopyOnWriteArrayList<>();

    private HttpServer collector;

    @BeforeEach
    void startCollector() throws IOException {
        collector = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        // 两个出口的路径各挂一个：通用 OTLP 是 /v1/traces，Langfuse 是 /api/public/otel/v1/traces。
        // 前缀匹配，所以挂在 /api/public/otel 上就能收全路径。
        collector.createContext("/v1/traces", this::record);
        collector.createContext("/api/public/otel", this::record);
        collector.start();
    }

    /** 收一次上送：路径、Content-Type、Authorization、原样的 body。 */
    private void record(com.sun.net.httpserver.HttpExchange exchange) throws IOException {
        byte[] body = exchange.getRequestBody().readAllBytes();
        received.add(new Received(exchange.getRequestURI().getPath(),
                exchange.getRequestHeaders().getFirst("Content-Type"),
                exchange.getRequestHeaders().getFirst("Authorization"), body));
        // 204 就够：OTLP 只看状态码，正文内容它不读。
        exchange.sendResponseHeaders(204, -1);
        exchange.close();
    }

    @AfterEach
    void stopCollector() {
        collector.stop(0);
    }

    /**
     * 没有指标注册表时的 {@link ObjectProvider}：这几条验的是"送没送到"，出口计数在
     * {@code GenAiMetricsTest} 里验，这里不需要多一层。
     */
    private static ObjectProvider<MeterRegistry> noMeters() {
        return new DefaultListableBeanFactory().getBeanProvider(MeterRegistry.class);
    }

    @Test
    @DisplayName("导出真的发出：collector 在 /v1/traces 上收到一段 protobuf（P14）")
    void spansReachTheCollectorAsOtlpHttp() {
        SdkTracerProvider provider = new ObservabilityAutoConfiguration().sdkTracerProvider(properties(1.0), noMeters());
        try {
            var span = provider.get("io.github.claw4j").spanBuilder("execution")
                    .setAttribute("claw4j.execution.id", "exec-1")
                    .startSpan();
            span.setAttribute("claw4j.outcome", "ok");
            span.end();
        }
        finally {
            flushAndClose(provider);
        }

        assertThat(received).as("close() 里先 flush 再关，这一段不该还留在队列里").isNotEmpty();
        assertThat(received.getFirst().path()).isEqualTo("/v1/traces");
        assertThat(received.getFirst().contentType())
                .as("OTLP HTTP 的 protobuf 就是这个 Content-Type；写成 zipkin 的 json 说明配错了 exporter")
                .isEqualTo("application/x-protobuf");
        assertThat(received.getFirst().body()).isNotEmpty();
    }

    @Test
    @DisplayName("关掉之前先 flush：还没到批次时间的 span 一条都不留在手里（P14）")
    void closingFlushesWhatIsStillInTheQueue() {
        // 默认的批次间隔是 5 秒，而这一段在毫秒内就结束了——不 flush 的话它们全丢。
        SdkTracerProvider provider = new ObservabilityAutoConfiguration().sdkTracerProvider(properties(1.0), noMeters());
        try {
            for (int i = 0; i < 3; i++) {
                var span = provider.get("io.github.claw4j").spanBuilder("model.turn")
                        .setAttribute("claw4j.execution.id", "run-" + (i + 1))
                        .startSpan();
                span.setAttribute("claw4j.tokens", "34");
                span.end();
            }
        }
        finally {
            flushAndClose(provider);
        }

        int exported = received.stream().mapToInt(request -> occurrences(request.body(), "model.turn")).sum();
        assertThat(exported).as("关之前 end 了三段，收端就该收到三段").isEqualTo(3);
    }

    @Test
    @DisplayName("采样比例 0：一条都不导，队列里也不留（P14）")
    void aZeroRatioExportsNothing() {
        SdkTracerProvider provider = new ObservabilityAutoConfiguration().sdkTracerProvider(properties(0.0), noMeters());
        try {
            var span = provider.get("io.github.claw4j").spanBuilder("execution").startSpan();
            span.setAttribute("claw4j.outcome", "ok");
            span.end();
        }
        finally {
            flushAndClose(provider);
        }

        assertThat(received).as("没采的 span 连队列都不进，自然也就没有请求").isEmpty();
    }

    @Test
    @DisplayName("端点写成完整路径也认：不拼成 /v1/traces/v1/traces（P14）")
    void theTracesPathIsNotDoubled() {
        assertThat(propertiesOf("http://collector:4318").tracesEndpoint())
                .isEqualTo("http://collector:4318/v1/traces");
        assertThat(propertiesOf("http://collector:4318/").tracesEndpoint())
                .as("结尾多一个斜杠是最常见的写法").isEqualTo("http://collector:4318/v1/traces");
        assertThat(propertiesOf("http://collector:4318/v1/traces").tracesEndpoint())
                .as("已经写全的照原样用").isEqualTo("http://collector:4318/v1/traces");
    }

    @Test
    @DisplayName("Langfuse 的摄取路径是 /api/public/otel/v1/traces：与通用出口的 /v1/traces 不是一回事（票 09）")
    void langfuseTracesPathIsNotDoubled() {
        assertThat(langfuse("http://localhost:3000").tracesEndpoint())
                .as("只给 host 是最常见的写法")
                .isEqualTo("http://localhost:3000/api/public/otel/v1/traces");
        assertThat(langfuse("https://cloud.langfuse.com/").tracesEndpoint())
                .as("结尾多一个斜杠要吃掉")
                .isEqualTo("https://cloud.langfuse.com/api/public/otel/v1/traces");
        assertThat(langfuse("http://localhost:3000/api/public/otel").tracesEndpoint())
                .as("给到 otel 前缀也认")
                .isEqualTo("http://localhost:3000/api/public/otel/v1/traces");
        assertThat(langfuse("http://localhost:3000/api/public/otel/v1/traces").tracesEndpoint())
                .as("已经写全的照原样用，不拼第二遍")
                .isEqualTo("http://localhost:3000/api/public/otel/v1/traces");
    }

    @Test
    @DisplayName("两个 key 都在才导：缺一个就不建出口，也不发一个必然 401 的请求（票 09）")
    void basicAuthOnlyWhenBothKeysPresent() {
        ObservabilityProperties.Langfuse ready = langfuse("http://localhost:3000");
        assertThat(ready.exporting()).isTrue();
        assertThat(ready.authorization())
                .as("Langfuse 只认 Basic base64(pk:sk)")
                .isEqualTo("Basic " + java.util.Base64.getEncoder()
                        .encodeToString("pk-lf-a:sk-lf-b".getBytes(StandardCharsets.UTF_8)));

        ObservabilityProperties.Langfuse noSecret =
                new ObservabilityProperties.Langfuse(true, "http://localhost:3000", "pk-lf-a", "");
        assertThat(noSecret.exporting()).as("缺 secret-key 时不导").isFalse();
        assertThat(noSecret.missing()).as("要说清缺的是哪一项，不是「没配好」").isEqualTo("secret-key");

        ObservabilityProperties.Langfuse off =
                new ObservabilityProperties.Langfuse(false, "http://localhost:3000", "pk-lf-a", "sk-lf-b");
        assertThat(off.exporting()).as("key 齐但开关关着也不导").isFalse();
    }

    @Test
    @DisplayName("两个出口并存：同一条 span 两边都收到，Langfuse 那份带 Basic 头（票 09）")
    void bothSinksReceiveTheSameSpan() {
        String base = "http://127.0.0.1:" + collector.getAddress().getPort();
        ObservabilityProperties properties = new ObservabilityProperties(true, base, "claw4j-test", 1.0,
                Duration.ofSeconds(5), 64, "1.2.3", "test", true,
                new ObservabilityProperties.Langfuse(true, base, "pk-lf-test", "sk-lf-test"),
                null, null, null, null, null, false);
        SdkTracerProvider provider = new ObservabilityAutoConfiguration().sdkTracerProvider(properties, noMeters());
        try {
            var span = provider.get("io.github.claw4j").spanBuilder("spring_ai chat_client").startSpan();
            span.end();
        }
        finally {
            flushAndClose(provider);
        }

        assertThat(received).extracting(Received::path)
                .as("两个出口各收一份，路径各是各的")
                .contains("/v1/traces", "/api/public/otel/v1/traces");
        Received toLangfuse = received.stream()
                .filter(request -> request.path().startsWith("/api/public/otel"))
                .findFirst()
                .orElseThrow();
        assertThat(toLangfuse.authorization()).as("Langfuse 那份必须带认证头").startsWith("Basic ");
        assertThat(occurrences(toLangfuse.body(), "spring_ai chat_client"))
                .as("同一条 span 真的进了 Langfuse 的载荷，不是只建了个 exporter")
                .isEqualTo(1);
    }

    /** 配好 key 的那一份 Langfuse 配置。 */
    private static ObservabilityProperties.Langfuse langfuse(String endpoint) {
        return new ObservabilityProperties.Langfuse(true, endpoint, "pk-lf-a", "sk-lf-b");
    }

    /** 先 flush 再关：与生产那条收尾路径同一个顺序（{@code FlushOnShutdown}）。 */
    private static void flushAndClose(SdkTracerProvider provider) {
        provider.forceFlush().join(5, java.util.concurrent.TimeUnit.SECONDS);
        provider.close();
    }

    /** 指向本地假 collector 的那一份配置。队列给小一点，不影响结论。 */
    private ObservabilityProperties properties(double sampleRatio) {
        return new ObservabilityProperties(true,
                "http://127.0.0.1:" + collector.getAddress().getPort(),
                "claw4j-test", sampleRatio, Duration.ofSeconds(5), 64,
                "1.2.3", "test", true, null, null, null, null, null, null, false);
    }

    private static ObservabilityProperties propertiesOf(String endpoint) {
        return new ObservabilityProperties(true, endpoint, "claw4j", 1.0, Duration.ofSeconds(5), 64,
                "", "", true, null, null, null, null, null, null, false);
    }

    /**
     * 某个字节序列在 body 里出现了几次。
     *
     * <p>用它数 span：span 名在 protobuf 里是按 UTF-8 原样编码的字段值，而这一段里
     * 每个 span 的 {@code name} 都不同（{@code model.turn} 只做 span 名用，不会被别的字段带上）。
     */
    private static int occurrences(byte[] body, String needle) {
        byte[] target = needle.getBytes(StandardCharsets.UTF_8);
        int count = 0;
        for (int i = 0; i + target.length <= body.length; i++) {
            boolean matched = true;
            for (int j = 0; j < target.length && matched; j++) {
                matched = body[i + j] == target[j];
            }
            if (matched) {
                count++;
            }
        }
        return count;
    }
}
