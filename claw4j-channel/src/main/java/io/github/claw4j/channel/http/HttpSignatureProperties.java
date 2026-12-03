package io.github.claw4j.channel.http;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

import java.time.Duration;

/**
 * 入口签名的配置：网关与服务共享一把密钥，请求带 {@code (timestamp, signature)}。
 *
 * <p>它证明的只有一件事——<b>调用方是那个持有密钥的网关</b>。证明不了"用户是谁"：
 * 用户仍然来自被签名的 {@code X-Claw4j-User}，只是不能再被中途换掉。要证明人，得接身份提供方。
 *
 * <p>开关默认关：这一步是"可以开"，不是"必须开"。但**打开而没给密钥就是启动失败**——
 * 空密钥也能算出签名（Hmac 允许空 key），于是它会"验得过"任何自造请求。那不是配置不全，是把门开着。
 *
 * @param enabled 总开关。关着时这条过滤器整条直通，启动会打一行 WARN 说清后果
 * @param secret 共享密钥。只从环境变量来（{@code CLAW4J_HTTP_SIGNATURE_SECRET}），不写进仓库
 * @param maxSkew 允许的时间偏差。窗口是这条防线唯一挡重放的东西，必须为正
 * @param header 签名头名。网关侧要同步改，否则全部 401
 * @param timestampHeader 时间戳头名，单位毫秒（10 位及以下按秒认，见过滤器注释）
 */
@ConfigurationProperties(prefix = "claw4j.channel.http.signature")
public record HttpSignatureProperties(Boolean enabled, String secret, Duration maxSkew,
                                      String header, String timestampHeader) {

    public HttpSignatureProperties() {
        this(false, "", Duration.ofMinutes(5), "X-Claw4j-Signature", "X-Claw4j-Timestamp");
    }

    /**
     * 标 {@link ConstructorBinding} 是因为这个 record 有两个构造器（紧凑的与无参的）：
     * 不标的话绑定层会去找无参构造，于是<b>所有配置都读不进来</b>，表现是"打开了开关、
     * 日志仍说 enabled=false"。与 {@code ToolSearchProperties} 同一个坑。
     */
    @ConstructorBinding
    public HttpSignatureProperties {
        enabled = enabled != null && enabled;
        secret = secret == null ? "" : secret;
        maxSkew = maxSkew == null ? Duration.ofMinutes(5) : maxSkew;
        header = header == null || header.isBlank() ? "X-Claw4j-Signature" : header;
        timestampHeader = timestampHeader == null || timestampHeader.isBlank()
                ? "X-Claw4j-Timestamp" : timestampHeader;
        if (enabled && secret.isBlank()) {
            throw new IllegalStateException(
                    "claw4j.channel.http.signature.enabled=true，但 CLAW4J_HTTP_SIGNATURE_SECRET 是空的："
                            + "空密钥也能算出签名，等于任何人都能自造一个「验得过」的请求。"
                            + "要么给它一把与网关共享的密钥，要么把开关关掉。");
        }
        if (maxSkew.isZero() || maxSkew.isNegative()) {
            throw new IllegalStateException(
                    "claw4j.channel.http.signature.max-skew 是 " + maxSkew + "："
                            + "窗口必须为正，0 或负数意味着每条请求一进来就已经过期。");
        }
    }

    /** 打开了吗。{@code Boolean} 拆箱的空安全版本——配置里没写时按关处理。 */
    public boolean applies() {
        return Boolean.TRUE.equals(enabled);
    }
}
