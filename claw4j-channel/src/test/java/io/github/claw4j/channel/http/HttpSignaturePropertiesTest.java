package io.github.claw4j.channel.http;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 开关打开却没给密钥：构造即失败，而不是等第一条请求被"验过"。
 *
 * <p>空密钥也能算出签名（Hmac 允许空 key），于是它会验得过任何自造请求——
 * 那不是配置不全，那是门开着。与 {@code DingtalkSignature} 同一条理由。
 */
class HttpSignaturePropertiesTest {

    @Test
    @DisplayName("开着却给空密钥：启动就失败，并点名环境变量")
    void refusesToStartWhenEnabledWithoutSecret() {
        assertThatThrownBy(() -> new HttpSignatureProperties(true, "  ", Duration.ofMinutes(5),
                "X-Claw4j-Signature", "X-Claw4j-Timestamp"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("CLAW4J_HTTP_SIGNATURE_SECRET")
                .hasMessageContaining("空密钥");
    }

    @Test
    @DisplayName("关着就允许没有密钥：默认部署不该被这一层挡住")
    void allowsMissingSecretWhenDisabled() {
        assertThatCode(() -> new HttpSignatureProperties(false, "", Duration.ofMinutes(5),
                "X-Claw4j-Signature", "X-Claw4j-Timestamp"))
                .as("开关关着时它只是个一行的直通")
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("窗口配成 0 就拒绝启动：那不是「最严」，是每条请求一进来就过期")
    void refusesNonPositiveWindow() {
        assertThatThrownBy(() -> new HttpSignatureProperties(true, "k", Duration.ZERO,
                "X-Claw4j-Signature", "X-Claw4j-Timestamp"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("max-skew");
    }

    @Test
    @DisplayName("配置真能读进来：多构造器的 record 不标 ConstructorBinding 会整套退回默认值")
    void bindsFromAPropertiesSource() {
        StandardEnvironment env = new StandardEnvironment();
        // 摘掉进程环境：否则 shell 里恰好有 CLAW4J_* 时这条用例会跟着环境变
        env.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        env.getPropertySources().addFirst(new MapPropertySource("test", Map.of(
                "claw4j.channel.http.signature.enabled", "true",
                "claw4j.channel.http.signature.secret", "k-from-config",
                "claw4j.channel.http.signature.max-skew", "90s")));

        HttpSignatureProperties bound = Binder.get(env)
                .bind("claw4j.channel.http.signature", Bindable.of(HttpSignatureProperties.class))
                .orElseThrow(() -> new AssertionError("这段配置绑不上：说明绑定层根本没走构造器"));

        assertThat(bound.applies())
                .as("实机上就是这么错的：打开开关、日志仍说 enabled=false——绑定退回了无参构造")
                .isTrue();
        assertThat(bound.secret()).isEqualTo("k-from-config");
        assertThat(bound.maxSkew()).isEqualTo(Duration.ofSeconds(90));
    }

    @Test
    @DisplayName("默认值：关、5 分钟窗口、两个头名")
    void defaultsAreOffWithFiveMinuteWindow() {
        HttpSignatureProperties defaults = new HttpSignatureProperties();

        assertThat(defaults.enabled()).as("这一步是「可以开」，不是「必须开」").isFalse();
        assertThat(defaults.maxSkew()).isEqualTo(Duration.ofMinutes(5));
        assertThat(defaults.header()).isEqualTo("X-Claw4j-Signature");
        assertThat(defaults.timestampHeader()).isEqualTo("X-Claw4j-Timestamp");
    }
}
