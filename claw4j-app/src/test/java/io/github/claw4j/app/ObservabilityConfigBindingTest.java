package io.github.claw4j.app;

import io.github.claw4j.observability.ObservabilityProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.util.ClassUtils;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;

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

    @Test
    @DisplayName("local 模板默认把 trace 导到 4318：带 local profile 起来就有后端（ADR-0064）")
    void localTemplateExportsToJaeger() {
        ObservabilityProperties properties = bind(load("application-local.yml.example"));

        assertThat(properties.enabled())
                .as("模板里没开的话，Jaeger 起着也永远是空的——那正是这一条要修的旧症状")
                .isTrue();
        assertThat(properties.exporting()).isTrue();
        assertThat(properties.tracesEndpoint())
                .as("指向 compose 里那个 jaeger 的 OTLP HTTP 口")
                .isEqualTo("http://localhost:4318/v1/traces");
    }

    @Test
    @DisplayName("默认 profile 不往外导：生产部署的 collector 地址不猜")
    void defaultProfileDoesNotExport() {
        ObservabilityProperties properties = bind(ENV);

        assertThat(properties.enabled())
                .as("这条是守：默认打开落在 local，不许有人顺手把全局改成 true——"
                        + "那等于给每个生产部署埋一个连不上的出口")
                .isFalse();
        assertThat(properties.exporting()).isFalse();
    }

    @Test
    @DisplayName("local 模板里 Langfuse 开关是开的，但没 key 就不导、且说得缺哪两项")
    void localTemplateWantsLangfuseButNeedsKeys() {
        ObservabilityProperties withoutKeys = bind(load("application-local.yml.example"));

        assertThat(withoutKeys.langfuse().enabled())
                .as("开关默认开着：缺的是凭据，这两件事要分得开")
                .isTrue();
        assertThat(withoutKeys.langfuse().exporting())
                .as("没有 key 就不导——真 Langfuse 会回 401，而 exporter 的失败只留一行日志")
                .isFalse();
        assertThat(withoutKeys.langfuse().missing())
                .as("要能点名缺什么，否则只能自己翻四个配置项")
                .isEqualTo("public-key、secret-key");

        // .env 里补上两个 key 之后才真的导（模拟环境变量，不是改 yml）
        ConfigurableEnvironment withKeys = load("application-local.yml.example");
        withKeys.getPropertySources().addFirst(new MapPropertySource("test-env", Map.of(
                "LANGFUSE_PUBLIC_KEY", "pk-test",
                "LANGFUSE_SECRET_KEY", "secret-test")));
        ObservabilityProperties resolved = bind(withKeys);

        assertThat(resolved.langfuse().exporting()).isTrue();
        assertThat(resolved.langfuse().tracesEndpoint())
                .as("Langfuse 的摄取路径与通用出口不是一回事")
                .isEqualTo("http://localhost:3000/api/public/otel/v1/traces");
        assertThat(resolved.langfuse().authorization())
                .as("Langfuse 只认 Basic base64(pk:sk)，不认 Bearer")
                .startsWith("Basic ");
    }

    @Test
    @DisplayName("compose 里的 jaeger 钉在具体版本：latest 一漂，文档里的判据跟着漂")
    void composePinsJaegerWithoutLatest() throws IOException {
        String compose = Files.readString(Path.of("../compose.yaml"));

        assertThat(compose)
                .as("compose 里没有 jaeger 服务，local 起来就没有后端，"
                        + "「默认打开」只剩发送端")
                .contains("\n  jaeger:");
        assertThat(compose)
                .as("镜像要钉版本，并且与手上那个容器的 digest 一致（1.76.0）")
                .contains("jaegertracing/all-in-one:1.76.0");
        assertThat(compose)
                .as("latest 会漂：同一个 compose 今天起 v1.76，明天可能就不是了")
                .doesNotContain("all-in-one:latest");
        assertThat(compose).contains("16686:16686").contains("4318:4318");
    }

    private static ObservabilityProperties bind() {
        return bind(ENV);
    }

    private static ObservabilityProperties bind(ConfigurableEnvironment environment) {
        return Binder.get(environment)
                .bind("claw4j.observability", Bindable.of(ObservabilityProperties.class))
                .orElseThrow(() -> new AssertionError("claw4j.observability 一段都绑不上"));
    }

    /** 读仓库里那份 application.yml。门禁要验的是"部署起来会是这个值"，手动构造的证明不了。 */
    private static ConfigurableEnvironment load() {
        return load("application.yml");
    }

    /**
     * 读一份 yml 并包成 Environment。
     *
     * <p>文件名直接给，不按 profile 推断：{@code application-local.yml.example} 是入库的模板，
     * 它旁边那份 {@code application-local.yml} 各人不同、不入库，测试不能依赖它。
     *
     * <p><b>把进程环境变量摘掉</b>：这里验的是"仓库里那份 yml 绑成什么"，而 {@code verify.sh} 会
     * 载入 {@code .env}，其中就有 {@code LANGFUSE_PUBLIC_KEY} 这类值。不摘的话同一条断言在
     * shell 里配了 key 时绿、没配时红——那条测试就变成了"在我机器上过"。
     */
    private static ConfigurableEnvironment load(String resource) {
        ConfigurableEnvironment environment = new StandardEnvironment();
        environment.getPropertySources()
                .remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        try {
            new YamlPropertySourceLoader().load(resource, new ClassPathResource(resource))
                    .forEach(environment.getPropertySources()::addLast);
        }
        catch (IOException failure) {
            throw new UncheckedIOException("读不到 " + resource, failure);
        }
        return environment;
    }
}
