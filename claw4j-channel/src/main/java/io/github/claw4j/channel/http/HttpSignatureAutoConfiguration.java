package io.github.claw4j.channel.http;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

/**
 * 只做一件事：让 {@link HttpSignatureProperties} 在任何 servlet 应用里都能被注入。
 *
 * <p>为什么不挂在 {@link HttpChannelAutoConfiguration} 上：那个类有
 * {@code claw4j.channel.http.enabled} 条件。关掉 HTTP 通道时端点全没了，但过滤器还在
 * 组件扫描里——它需要这份配置才能判断"该不该拦"。让配置跟着通道开关一起消失，
 * 结果是"关掉通道之后应用起不来"，那是最难查的一种。
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@EnableConfigurationProperties(HttpSignatureProperties.class)
public class HttpSignatureAutoConfiguration {
}
