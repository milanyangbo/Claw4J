package io.github.claw4j.agent.observability.quality;

import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 把分数写进 Langfuse 的 Scores（{@code POST /api/public/scores}）。
 *
 * <p>为什么不用 Langfuse 的 Java SDK：那个仓库 74 星、Maven 上最后一个版本是 0.3.0（2026-08），
 * 按仓库的四道筛够不上引依赖的线（非官方项目要 1000 星，500 以下只能当参考实现），
 * 而我们只需要一个 POST。用 classpath 上本来就有的 {@link RestClient}。
 *
 * <p>为什么分数挂在 {@code observationId} 上：语义约定要求分数指向**被评估的那次推理**
 * （"SHOULD be parented to GenAI operation span being evaluated"）。只挂 trace 的话，
 * 一轮里打了三次模型就分不清是给哪一次打的。
 *
 * <p>{@code dataType} 显式写 {@code BOOLEAN}：不写就默认 numeric，界面上会变成一个小数，
 * 而这两个判定本来就是二值的。
 */
public class LangfuseScoreSink implements QualityScoreSink {

    /** Langfuse 的分数入口。路径写死：它是公开 API 的一部分，不随版本变。 */
    static final String SCORES_PATH = "/api/public/scores";

    /** 连不上就别等：评估是旁路，不该占着线程。 */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);

    /** 判分与上报都是后台事，超过这个时间宁可丢掉这一条。 */
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(5);

    private final RestClient http;

    /**
     * @param endpoint  基地址，例如 {@code http://localhost:3000}
     * @param publicKey 项目公钥
     * @param secretKey 项目私钥
     */
    public LangfuseScoreSink(String endpoint, String publicKey, String secretKey) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(CONNECT_TIMEOUT);
        factory.setReadTimeout(READ_TIMEOUT);
        this.http = RestClient.builder()
                .baseUrl(endpoint)
                .requestFactory(factory)
                .defaultHeaders(headers -> headers.setBasicAuth(publicKey, secretKey))
                .build();
    }

    @Override
    public void accept(Score score) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("traceId", score.traceId());
        body.put("observationId", score.spanId());
        body.put("name", score.name());
        body.put("value", score.value());
        body.put("dataType", "BOOLEAN");
        http.post()
                .uri(SCORES_PATH)
                .body(body)
                .retrieve()
                .toBodilessEntity();
    }
}
