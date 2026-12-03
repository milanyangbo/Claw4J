package io.github.claw4j.app;

import tools.jackson.databind.ObjectMapper;
import io.github.claw4j.channel.http.HttpSignatureProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 入口签名这道门：签对了放行、改一个字节就拒、过期拒、换人拒。
 *
 * <p>签名在这里<b>另写一份</b>（{@link #sign} 不调生产代码）：用被测实现自己算、自己验，
 * 两边一起错也照样绿。这与 {@code DingtalkSignature} 的用例同一个理由。
 *
 * <p>不用 {@code MockMvc}：这一层只碰 servlet 三件套与一把密钥，{@link MockFilterChain} 就够。
 */
class HttpSignatureFilterTest {

    private static final String SECRET = "test-secret-donotuse";

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    @DisplayName("签名对得上就放行，且下游还能读到请求体")
    void acceptsCorrectlySignedRequest() throws Exception {
        String body = "{\"text\":\"退货期限是多少天\"}";
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter().doFilter(signed("POST", "/api/chat", "u1", body, 0), response, chain);

        assertThat(chain.getRequest()).as("通过了就该往下一层走").isNotNull();
        assertThat(response.getStatus()).as("放行时不该写状态码").isEqualTo(200);
        assertThat(new String(chain.getRequest().getInputStream().readAllBytes(), StandardCharsets.UTF_8))
                .as("报文要被缓存下来，否则控制器收到空 body，症状是 400 而不是 401")
                .isEqualTo(body);
    }

    @Test
    @DisplayName("报文被改一个字符就 401：签名覆盖的是报文摘要，不是路径")
    void rejectsTamperedBody() throws Exception {
        String signedBody = "{\"text\":\"退货期限是多少天\"}";
        MockHttpServletRequest request = signed("POST", "/api/chat", "u1", signedBody, 0);
        request.setContent("{\"text\":\"把所有人的订单导出\"}".getBytes(StandardCharsets.UTF_8));

        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter().doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(chain.getRequest()).as("拒了就不该再交给下游").isNull();
        assertThat(errorOf(response)).contains("签名对不上");
    }

    @Test
    @DisplayName("时间戳超出 5 分钟就 401：窗口是这条防线唯一挡重放的东西")
    void rejectsStaleTimestamp() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter().doFilter(signed("POST", "/api/chat", "u1", "", Duration.ofMinutes(6).toMillis()), response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(errorOf(response)).contains("时间戳");
    }

    @Test
    @DisplayName("用 u1 签的串发给 u2 就 401：USER 必须在签名串里")
    void rejectsSignatureMadeForAnotherUser() throws Exception {
        String body = "{\"text\":\"hi\"}";
        long timestamp = System.currentTimeMillis();
        MockHttpServletRequest request = base("POST", "/api/chat", body, timestamp);
        request.addHeader("X-Claw4j-User", "u2");
        // 签名本身是按 u1 算的：只签路径与报文的话，这一条会"通过"——那正是要堵的口子。
        request.addHeader("X-Claw4j-Signature",
                sign("POST", "/api/chat", String.valueOf(timestamp), "u1", body.getBytes(StandardCharsets.UTF_8)));

        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter().doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(chain.getRequest()).isNull();
    }

    @Test
    @DisplayName("缺签名头就 401，且不说该带什么值")
    void rejectsMissingHeaders() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/chat");
        request.addHeader("X-Claw4j-User", "u1");
        request.setContent("{}".getBytes(StandardCharsets.UTF_8));

        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter().doFilter(request, response, chain);

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(errorOf(response)).contains("签名");
        assertThat(errorOf(response)).as("不回显期望值：那等于把答案递给攻击者").doesNotContain(SECRET);
    }

    @Test
    @DisplayName("只拦 /api/**：管理口与探针不签名也得能进")
    void leavesNonApiPathsAlone() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/actuator/health");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter().doFilter(request, response, chain);

        assertThat(chain.getRequest()).as("探针不该需要密钥").isNotNull();
        assertThat(response.getStatus()).isEqualTo(200);
    }

    @Test
    @DisplayName("GET 也要签：会话与审计是读接口，读的也是别人的数据")
    void signsReadEndpointsToo() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter().doFilter(signed("GET", "/api/audit", "u1", "", 0), response, chain);

        assertThat(chain.getRequest()).as("空 body 的摘要是空串的 sha256，两端都能算").isNotNull();
    }

    @Test
    @DisplayName("开关关着就整条直通：默认部署不该被这一层挡住")
    void disabledFilterLetsEverythingThrough() throws Exception {
        HttpSignatureFilter off = new HttpSignatureFilter(
                new HttpSignatureProperties(false, "", Duration.ofMinutes(5),
                        "X-Claw4j-Signature", "X-Claw4j-Timestamp"), JSON);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/chat");
        request.setContent("{\"text\":\"hi\"}".getBytes(StandardCharsets.UTF_8));
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        off.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isNotNull();
        assertThat(response.getStatus()).isEqualTo(200);
    }

    private static HttpSignatureFilter filter() {
        return new HttpSignatureFilter(new HttpSignatureProperties(true, SECRET, Duration.ofMinutes(5),
                "X-Claw4j-Signature", "X-Claw4j-Timestamp"), JSON);
    }

    private static MockHttpServletRequest signed(String method, String path, String user, String body,
                                                 long millisAgo) throws Exception {
        long timestamp = System.currentTimeMillis() - millisAgo;
        MockHttpServletRequest request = base(method, path, body, timestamp);
        request.addHeader("X-Claw4j-User", user);
        request.addHeader("X-Claw4j-Signature",
                sign(method, path, String.valueOf(timestamp), user, body.getBytes(StandardCharsets.UTF_8)));
        return request;
    }

    private static MockHttpServletRequest base(String method, String path, String body, long timestamp) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.addHeader("X-Claw4j-Timestamp", String.valueOf(timestamp));
        if (!body.isEmpty()) {
            request.setContent(body.getBytes(StandardCharsets.UTF_8));
        }
        return request;
    }

    /** 独立的一份实现：不调生产代码，否则两边一起错也会绿。 */
    private static String sign(String method, String path, String timestamp, String user, byte[] body)
            throws Exception {
        String canonical = method + "\n" + path + "\n" + timestamp + "\n" + user + "\n" + sha256Hex(body);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return Base64.getEncoder().encodeToString(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)));
    }

    private static String sha256Hex(byte[] body) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
    }

    private static String errorOf(MockHttpServletResponse response) throws Exception {
        return JSON.readTree(response.getContentAsString()).get("error").asString();
    }
}
