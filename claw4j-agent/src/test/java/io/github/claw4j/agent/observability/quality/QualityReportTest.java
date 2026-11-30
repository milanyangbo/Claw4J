package io.github.claw4j.agent.observability.quality;

import com.sun.net.httpserver.HttpServer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.logs.LogRecordProcessor;
import io.opentelemetry.sdk.logs.ReadWriteLogRecord;
import io.opentelemetry.sdk.logs.SdkLoggerProvider;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 两个出口的报文对不对——判得准不准是 {@link QualityEvaluationTest} 的事。
 *
 * <p>这两条都断言**发出去的那一份**：一个是真实收一遍 HTTP body，一个是接一个 log processor
 * 取事件。只断言常量等于字面量证明不了任何事，常量写错了测试照样绿。
 */
class QualityReportTest {

    /** 与 {@link QualityEvaluationTest} 用同一对 id。 */
    private static final String TRACE = "4bf92f3577b34da6a3ce929d0e0e4736";

    private static final String SPAN = "00f067aa0ba902b7";

    private HttpServer server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    @DisplayName("Scores 报文带 traceId、observationId、0/1 与 BOOLEAN")
    void scoreCarriesTraceAndObservation() throws IOException {
        List<String> bodies = new CopyOnWriteArrayList<>();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(LangfuseScoreSink.SCORES_PATH, exchange -> {
            bodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] empty = "{}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, empty.length);
            exchange.getResponseBody().write(empty);
            exchange.close();
        });
        server.start();
        LangfuseScoreSink sink = new LangfuseScoreSink(
                "http://127.0.0.1:" + server.getAddress().getPort(), "pk-lf-test", "sk-lf-test");

        sink.accept(new QualityScoreSink.Score(TRACE, SPAN, QualityScoreSink.Score.RELEVANCE, 1.0, "relevant"));

        assertThat(bodies).hasSize(1);
        assertThat(bodies.getFirst())
                .as("observationId 决定这条分数挂在哪一次推理上；少了它就只剩 trace 级")
                .contains("\"traceId\":\"" + TRACE + "\"")
                .contains("\"observationId\":\"" + SPAN + "\"")
                .contains("\"name\":\"relevance\"")
                .contains("\"dataType\":\"BOOLEAN\"");
    }

    @Test
    @DisplayName("事件名与三个属性名逐字对得上语义约定")
    void eventFollowsSemconvNames() {
        List<ReadWriteLogRecord> records = new CopyOnWriteArrayList<>();
        SdkLoggerProvider provider = SdkLoggerProvider.builder()
                .addLogRecordProcessor(new LogRecordProcessor() {
                    @Override
                    public void onEmit(Context context, ReadWriteLogRecord logRecord) {
                        records.add(logRecord);
                    }
                })
                .build();
        OtelEventSink sink = new OtelEventSink(provider);

        sink.accept(new QualityScoreSink.Score(TRACE, SPAN, QualityScoreSink.Score.FAITHFULNESS, 0.0, "fail"));

        assertThat(records).hasSize(1);
        ReadWriteLogRecord record = records.getFirst();
        assertThat(record.getEventName())
                .as("名字是标准里 MUST 的那个").isEqualTo("gen_ai.evaluation.result");
        assertThat(record.getAttribute(AttributeKey.stringKey("gen_ai.evaluation.name")))
                .isEqualTo("faithfulness");
        assertThat(record.getAttribute(AttributeKey.doubleKey("gen_ai.evaluation.score.value")))
                .isEqualTo(0.0);
        assertThat(record.getAttribute(AttributeKey.stringKey("gen_ai.evaluation.score.label")))
                .as("0 分必须配 fail，不能是 0 却写 pass").isEqualTo("fail");
        assertThat(record.getSpanContext().getTraceId())
                .as("事件要指向被评估的那条 trace，否则分数无处可归").isEqualTo(TRACE);
        assertThat(record.getSpanContext().getSpanId()).isEqualTo(SPAN);
        provider.close();
    }
}
