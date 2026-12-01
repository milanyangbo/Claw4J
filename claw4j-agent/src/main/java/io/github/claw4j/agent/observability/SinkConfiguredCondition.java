package io.github.claw4j.agent.observability;

import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * 「至少有一个出口配好了才造 provider」这个条件。
 *
 * <p>不用 {@code @ConditionalOnProperty(value = "claw4j.observability.endpoint")}：那个注解只判断
 * 属性存在且不是 false，而 {@code endpoint: ${OTLP_ENDPOINT:}} 在没配环境变量时恰好是「存在且为空」
 * ——条件成立，然后 exporter 去连一个默认入口，于是持续刷连接被拒的日志，而真正缺的那一项没人说。
 * 同一个坑在通道那几个条件类上已经踩过（见 {@code SlackConfiguredCondition}）。
 *
 * <p><b>为什么是两个出口一起判</b>：只配 Langfuse 而不配通用端点是完全合法的部署（只想要 LLM 视角，
 * 不要 Jaeger）。按 {@code endpoint} 单判的话，那种部署里 provider 根本不建，Langfuse 一条也收不到，
 * 而配置看着是对的。
 *
 * <p>判据不在这里重新实现一遍「什么算配好」：绑定一次 {@link ObservabilityProperties}，问它
 * {@link ObservabilityProperties#exportingAny()}。否则 {@code public-key} 与 {@code secret-key}
 * 必须同时存在这条规则会出现在两个地方，改一处忘一处时表现是「条件成立、出口没建」。
 *
 * <p><b>控制台也算一个出口</b>（票 01）：它默认开，所以「观测开着、一个远端都不配」的部署现在也有
 * provider。不加这一条的话，那种部署会被判成没出口——provider 不建，连 MDC 里的 traceId 都没有，
 * 而这恰好是本机排障最常用的那种起法。
 */
class SinkConfiguredCondition implements Condition {

    /** 配置前缀。与 {@code @ConfigurationProperties} 那一个一致。 */
    static final String PREFIX = "claw4j.observability";

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        Environment environment = context.getEnvironment();
        ObservabilityProperties properties = Binder.get(environment)
                .bind(PREFIX, Bindable.of(ObservabilityProperties.class))
                .orElseGet(ObservabilityProperties::defaults);
        return properties.exportingAny() || properties.consoleExporting();
    }
}
