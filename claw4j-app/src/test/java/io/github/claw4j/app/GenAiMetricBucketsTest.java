package io.github.claw4j.app;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 指标桶这一层（ADR-0065）：桶只由代码里的 SLO 边界决定，不额外要求自动生成的百分位桶。
 *
 * <p>为什么要有这几条：代码里那套 SLO（时长 0.01…60、token 1…67108864）一直是对的，
 * 坏在 yml 又打开了 {@code percentiles-histogram}。实测改前一条时长指标在
 * {@code /actuator/prometheus} 里有 **285** 个桶（两条 token 分布各 276 个），
 * 只剩零星几个桶有计数——{@code histogram_quantile} 落在一两个桶里，p95/p99 等于没算。
 *
 * <p><b>为什么这里只验配置、不验桶数</b>：手搓一个 {@code DistributionSummary} 复现不出实机那 285 个桶
 * （实测：只 {@code publishPercentileHistogram()} 是 0 个桶，只给 SLO 是 12 个，两者相加也不到 30），
 * 说明生成那套桶的还有一层不在这个 builder 上。硬在单测里断言一个复现不出来的数字，等于把猜测写进测试。
 * 所以这里锁的是"有没有要求自动桶"这个输入，后果由实机抓取证明（读数见 ADR-0065 与
 * {@code docs/acceptance/2026-12-02/metrics-buckets/}）。
 */
class GenAiMetricBucketsTest {

    private static final ConfigurableEnvironment ENV = load();

    /** 时长指标：标准单位 {@code s}。 */
    private static final String DURATION = "gen_ai.client.inference.duration";

    /** token 分布：标准单位 {@code {token}}。 */
    private static final String INPUT_TOKENS = "gen_ai.client.inference.operation.input_tokens";

    private static final String OUTPUT_TOKENS = "gen_ai.client.inference.operation.output_tokens";

    @Test
    @DisplayName("时长指标不要求自动百分位桶：桶只由代码里的 SLO 边界决定")
    void durationDoesNotRequestGeneratedBuckets() {
        assertThat(publishesGeneratedBuckets(DURATION))
                .as("打开它就是 285 个桶、上界到 4.2e18 秒，而真实延迟是 0.8–40 秒")
                .isFalse();
    }

    @Test
    @DisplayName("两条 token 分布同理：不要求自动百分位桶")
    void tokenDistributionDoesNotRequestGeneratedBuckets() {
        assertThat(publishesGeneratedBuckets(INPUT_TOKENS))
                .as("改前 276 个桶，而真实 token 是几百到几千")
                .isFalse();
        assertThat(publishesGeneratedBuckets(OUTPUT_TOKENS)).isFalse();
    }

    @Test
    @DisplayName("不配客户端分位数：Prometheus 抓取根本不读它")
    void noClientSidePercentilesConfigured() {
        assertThat(keysStartingWith("management.metrics.distribution.percentiles."))
                .as("实测抓取里一条 quantile 序列都没有：留着只会让人以为 p95 有地方可查")
                .isEmpty();
    }

    /**
     * 这条指标在 yml 里是否被要求发布自动百分位桶（Boot 的 {@code percentiles-histogram}）。
     *
     * <p>按扁平键直接读：这个键本身带点（{@code gen_ai.client.…}），用 Binder 拼嵌套名会被判成非法名字。
     */
    private static boolean publishesGeneratedBuckets(String metric) {
        return Boolean.parseBoolean(ENV.getProperty(
                "management.metrics.distribution.percentiles-histogram." + metric));
    }

    /** 环境里以某个前缀开头的属性名。yml 被拍平成「点分全名」，所以能这样扫。 */
    private static List<String> keysStartingWith(String prefix) {
        List<String> names = new ArrayList<>();
        for (PropertySource<?> source : ENV.getPropertySources()) {
            if (source instanceof EnumerablePropertySource<?> enumerable) {
                for (String name : enumerable.getPropertyNames()) {
                    if (name.startsWith(prefix)) {
                        names.add(name);
                    }
                }
            }
        }
        return names;
    }

    /**
     * 读仓库里那份 application.yml。
     *
     * <p>摘掉进程环境变量：验的是"仓库里那份 yml 配成什么"，不能被 shell 里的 {@code .env} 影响。
     */
    private static ConfigurableEnvironment load() {
        ConfigurableEnvironment environment = new StandardEnvironment();
        environment.getPropertySources()
                .remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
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
