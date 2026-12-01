package io.github.claw4j.app;

import io.github.claw4j.agent.observability.ObservabilityProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.util.ClassUtils;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * 部署配置这一层（票 17）：价目表、质量开关、Prometheus 出口。
 *
 * <p>为什么要有这几条：前两样都是"代码有、配置没有"的地方——`costOf` 写好了但 yml 里没有
 * `pricing` 段，`gen_ai.usage.cost` 一个都不写；`quality` 默认 false，质量一条不跑。
 * 这类缺陷在本地看不出来（指标确实在，只是永远空着），只有把 yml 真读一遍才发现。
 *
 * <p>读的是**仓库里那份 application.yml**，不是手搓的属性：手动构造的 properties 证明不了
 * "部署起来会是这个值"，那正是要验的东西。
 */
class ObservabilityConfigBindingTest {

    private static final ConfigurableEnvironment ENV = load();

    /** 周一 02:00 UTC：DeepSeek 的高峰窗口内。 */
    private static final Instant PEAK = Instant.parse("2026-11-30T02:00:00Z");

    /** 周一 00:30 UTC：高峰之外，错峰半价。 */
    private static final Instant OFF_PEAK = Instant.parse("2026-11-30T00:30:00Z");

    @Test
    @DisplayName("yml 里的价目表能绑进 pricing：两个模型都有价，没配的模型仍然是「不知道」")
    void pricingBindsFromApplicationYml() {
        ObservabilityProperties properties = bind();

        assertThat(properties.costOf("deepseek-flash", 1_000_000, 0, 0, PEAK))
                .as("deepseek-flash 输入 $0.30/1M（官方页 2026-11-30 峰时价）")
                .hasValueCloseTo(0.30, within(1e-9));
        assertThat(properties.costOf("deepseek-flash", 0, 0, 1_000_000, PEAK))
                .as("输出 $1.20/1M")
                .hasValueCloseTo(1.20, within(1e-9));
        assertThat(properties.costOf("deepseek-v4-pro", 1_000_000, 0, 0, PEAK))
                .as("pro 输入 $1.32/1M")
                .hasValueCloseTo(1.32, within(1e-9));
        assertThat(properties.costOf("deepseek-flash", 1_000_000, 1_000_000, 0, PEAK))
                .as("全部命中缓存时是命中价 $0.006/1M（票 21）")
                .hasValueCloseTo(0.006, within(1e-9));
        assertThat(properties.costOf("deepseek-flash", 1_000_000, 0, 0, OFF_PEAK))
                .as("错峰时段半价：yml 里的 pricing-windows 真的绑上了（票 22）")
                .hasValueCloseTo(0.15, within(1e-9));
        assertThat(properties.costOf("deepseek-flash", 1_000_000, 0, 0,
                Instant.parse("2026-12-05T02:00:00Z")))
                .as("周六整天算错峰，哪怕时刻落在工作日的高峰窗口里")
                .hasValueCloseTo(0.15, within(1e-9));
        assertThat(properties.costOf("没配过的模型", 1_000, 0, 1_000, PEAK))
                .as("没配价就返回空：不写 0，也不拿别的模型的价估算")
                .isEmpty();
    }

    @Test
    @DisplayName("质量评估默认开：不设环境变量也判 1%")
    void qualityIsOnByDefault() {
        ObservabilityProperties properties = bind();

        assertThat(properties.quality().enabled())
                .as("默认关的话，质量指标永远是空的——那等于没做")
                .isTrue();
        assertThat(properties.quality().sampleRatio()).isEqualTo(0.01);
    }

    @Test
    @DisplayName("控制台 span 出口默认开：不配 console-spans 也打得出 span（票 01）")
    void consoleSpansAreOnByDefault() {
        assertThat(bind().consoleSpans())
                .as("默认关的话，想看一眼 span 还得先改配置重启——本机排障不会有人这么干")
                .isTrue();
    }

    @Test
    @DisplayName("Prometheus 端点被暴露，且注册表真的在 classpath 上")
    void prometheusIsExposed() {
        List<String> exposed = Binder.get(ENV)
                .bind("management.endpoints.web.exposure.include", Bindable.listOf(String.class))
                .orElse(List.of());

        assertThat(exposed).as("只有 health,metrics 的话，部署侧没得抓").contains("prometheus");
        assertThat(ClassUtils.isPresent("io.micrometer.prometheusmetrics.PrometheusMeterRegistry",
                getClass().getClassLoader()))
                .as("暴露了端点却没有注册表，/actuator/prometheus 会 404")
                .isTrue();
    }

    private static ObservabilityProperties bind() {
        return Binder.get(ENV)
                .bind("claw4j.observability", Bindable.of(ObservabilityProperties.class))
                .orElseThrow(() -> new AssertionError("claw4j.observability 一段都绑不上"));
    }

    private static ConfigurableEnvironment load() {
        ConfigurableEnvironment environment = new StandardEnvironment();
        try {
            new YamlPropertySourceLoader().load("application", new ClassPathResource("application.yml"))
                    .forEach(environment.getPropertySources()::addLast);
        }
        catch (IOException failure) {
            throw new UncheckedIOException("读不到 application.yml", failure);
        }
        return environment;
    }
}
