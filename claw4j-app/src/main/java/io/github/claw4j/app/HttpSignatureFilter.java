package io.github.claw4j.app;

import tools.jackson.databind.ObjectMapper;
import io.github.claw4j.channel.http.HttpChatController;
import io.github.claw4j.channel.http.HttpPrincipalResolver;
import io.github.claw4j.channel.http.HttpSignatureProperties;
import jakarta.annotation.PostConstruct;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;

/**
 * 入口签名：{@code /api/**} 的每条请求都要证明"是那个持有密钥的网关发来的"。
 *
 * <p>为什么必须有这一层：这条服务的身份就是 {@code X-Claw4j-User}，而它自己无从判断那个头是不是
 * 网关写的（{@code HttpChannelProperties} 的注释）。多租户押后之后，签名是唯一的信任边界。
 *
 * <p>签名串（换行分隔，顺序不能变）：
 *
 * <pre>
 *   METHOD \n PATH \n TIMESTAMP \n USER \n sha256hex(BODY)
 * </pre>
 *
 * <p><b>{@code USER} 必须进串</b>：只签路径与报文的话，"签名对、用户被换"是通的——而身份就是这个头，
 * 换掉它就等于换了一个人。
 *
 * <p><b>报文要先缓存</b>：签名要用 body，控制器也要用 body，而流只能读一次。所以这里包一层
 * {@link CachedBodyRequest}，下游读到的是缓存，不是空流。（不缓存的症状是 400，不是 401，很容易
 * 被当成客户端的错。）
 *
 * <p>它证明不了用户是谁——只能证明网关。要证明人得接身份提供方（ADR-0068 的退场条件）。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class HttpSignatureFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(HttpSignatureFilter.class);

    /** 只守业务口。管理口本来就只绑 127.0.0.1，探针也不该要密钥。 */
    private static final String API_PREFIX = "/api/";

    private static final String ALGORITHM = "HmacSHA256";

    /**
     * 秒级时间戳的位数上限，超过它按毫秒解释。
     *
     * <p>两种都认的成本是一行：网关侧用秒还是毫秒是不可控的，而认错的症状是<b>全部请求被拒</b>——
     * 那时没人会先想到是单位问题。与 {@code DingtalkSignature} 同一个判据。
     */
    private static final int SECONDS_DIGITS = 10;

    private final HttpSignatureProperties properties;

    private final ObjectMapper json;

    private final byte[] secret;

    public HttpSignatureFilter(HttpSignatureProperties properties, ObjectMapper json) {
        this.properties = properties;
        this.json = json;
        this.secret = properties.secret().getBytes(StandardCharsets.UTF_8);
    }

    /** 关着时把后果说清。只打一次，不是每条请求打一遍。 */
    @PostConstruct
    void reportIfDisabled() {
        if (!properties.applies()) {
            log.warn("claw4j.channel.http.signature.enabled=false：这个进程信任任何能到达端口的人，"
                    + "{} 写什么身份就是什么身份。要守住这一层，配 CLAW4J_HTTP_SIGNATURE_SECRET "
                    + "并把开关打开。", HttpPrincipalResolver.USER_HEADER);
        }
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !properties.applies() || !request.getRequestURI().startsWith(API_PREFIX);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        CachedBodyRequest cached = new CachedBodyRequest(request);

        String timestamp = cached.getHeader(properties.timestampHeader());
        String signature = cached.getHeader(properties.header());
        if (isBlank(timestamp) || isBlank(signature)) {
            reject(request, response, "缺少签名头 " + properties.timestampHeader()
                    + " / " + properties.header());
            return;
        }
        if (!withinWindow(timestamp.strip())) {
            reject(request, response, "时间戳超出窗口（" + properties.maxSkew().toMinutes()
                    + " 分钟），检查两端时钟");
            return;
        }
        String user = cached.getHeader(HttpPrincipalResolver.USER_HEADER);
        String expected = sign(request.getMethod(), request.getRequestURI(), timestamp.strip(),
                user == null ? "" : user, cached.body());
        // 定长比较：按位短路会把"前几位对不对"从耗时里漏出去。
        if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
                signature.strip().getBytes(StandardCharsets.UTF_8))) {
            reject(request, response, "签名对不上");
            return;
        }
        chain.doFilter(cached, response);
    }

    /**
     * 算一遍签名。
     *
     * @param method    HTTP 方法
     * @param path      请求路径（{@code getRequestURI()}，含 context path）
     * @param timestamp 时间戳原串（进串的是原值，不是解析后的数）
     * @param user      用户标识原值，缺失为空串
     * @param body      原始报文
     * @return Base64 的签名
     */
    String sign(String method, String path, String timestamp, String user, byte[] body) {
        String canonical = method + "\n" + path + "\n" + timestamp + "\n" + user + "\n" + sha256Hex(body);
        try {
            Mac mac = Mac.getInstance(ALGORITHM);
            mac.init(new SecretKeySpec(secret, ALGORITHM));
            return Base64.getEncoder().encodeToString(mac.doFinal(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException | java.security.InvalidKeyException impossible) {
            // HmacSHA256 是 JDK 必备算法；走到这里说明运行环境坏了，不是配置问题
            throw new IllegalStateException("算不出入口签名：这个 JVM 不支持 " + ALGORITHM, impossible);
        }
    }

    /**
     * 时间戳是否在窗口内。<b>解析不出来也判非法</b>：一个看不懂的时间戳不能当作"大概是对的"。
     *
     * @param timestamp 毫秒（10 位及以下按秒认）
     * @return 在窗口内为 {@code true}
     */
    private boolean withinWindow(String timestamp) {
        long value;
        try {
            value = Long.parseLong(timestamp);
        } catch (NumberFormatException notANumber) {
            return false;
        }
        long thenMillis = timestamp.length() <= SECONDS_DIGITS ? value * 1000L : value;
        return Math.abs(System.currentTimeMillis() - thenMillis) <= properties.maxSkew().toMillis();
    }

    /**
     * 回 401。消息只说哪一项没过，<b>不回显期望值</b>——那等于把答案递给攻击者。
     *
     * @param request  请求，只用来记日志
     * @param response 响应
     * @param reason   给调用方看的一句话
     */
    private void reject(HttpServletRequest request, HttpServletResponse response, String reason)
            throws IOException {
        log.warn("入口签名不通过，拒绝 {} {}：{}", request.getMethod(), request.getRequestURI(), reason);
        response.setStatus(HttpStatus.UNAUTHORIZED.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        json.writeValue(response.getWriter(), new HttpChatController.ErrorResponse(reason));
    }

    private static String sha256Hex(byte[] body) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("算不出报文摘要：这个 JVM 不支持 SHA-256", impossible);
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /**
     * 把报文读进内存，之后 {@code getInputStream} / {@code getReader} 都从缓存给。
     *
     * <p>没有它，签名读掉了流，控制器读到空 body。
     */
    private static final class CachedBodyRequest extends HttpServletRequestWrapper {

        private final byte[] body;

        CachedBodyRequest(HttpServletRequest request) throws IOException {
            super(request);
            this.body = request.getInputStream().readAllBytes();
        }

        byte[] body() {
            return body;
        }

        @Override
        public ServletInputStream getInputStream() {
            return new CachedStream(body);
        }

        @Override
        public BufferedReader getReader() {
            String encoding = getCharacterEncoding();
            Charset charset = encoding == null ? StandardCharsets.UTF_8 : Charset.forName(encoding);
            return new BufferedReader(new InputStreamReader(getInputStream(), charset));
        }
    }

    /** 只读一遍的报文流。 */
    private static final class CachedStream extends ServletInputStream {

        private final byte[] body;

        private int position;

        CachedStream(byte[] body) {
            this.body = body;
        }

        @Override
        public int read() {
            return position >= body.length ? -1 : body[position++] & 0xFF;
        }

        @Override
        public boolean isFinished() {
            return position >= body.length;
        }

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public void setReadListener(ReadListener listener) {
            // 报文已经在内存里，不存在"稍后才有数据"：异步读这条路径不需要
            throw new UnsupportedOperationException("签名过滤器缓存的是整份报文，不支持异步读");
        }
    }
}
