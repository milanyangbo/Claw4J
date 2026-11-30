package io.github.claw4j.agent.observability;

import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.core.env.Environment;
import org.springframework.core.type.AnnotatedTypeMetadata;

/**
 * 「配了 logs 出口才造 logger provider」这个条件。
 *
 * <p>与 {@link SinkConfiguredCondition} 分开判：trace 与事件是两条路，共用一个判据会让
 * 「只配了 Jaeger」的部署凭空多出一条永远发不出去、只会刷 404 的队列。
 *
 * <p>判据同样不在这里重新实现：绑定一次 {@link ObservabilityProperties}，问它
 * {@link ObservabilityProperties#logsEndpoint()} 是不是空。
 */
class LogsConfiguredCondition implements Condition {

    /** 配置前缀。与 {@code @ConfigurationProperties} 那一个一致。 */
    static final String PREFIX = "claw4j.observability";

    @Override
    public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
        Environment environment = context.getEnvironment();
        ObservabilityProperties properties = Binder.get(environment)
                .bind(PREFIX, Bindable.of(ObservabilityProperties.class))
                .orElseGet(ObservabilityProperties::defaults);
        return !properties.logsEndpoint().isEmpty();
    }
}
