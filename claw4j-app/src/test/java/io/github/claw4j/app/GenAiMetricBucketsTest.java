package io.github.claw4j.app;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 指标桶这一层（ADR-0065）：桶只由代码里的 serviceLevelObjectives 决定。
 *
 * <p>锁的是配置输入而不是桶数：手搓一个 DistributionSummary 复现不出实机那两百多个桶
 * （只开百分位直方图是 0 个、只给 SLO 是 12 个），后果由实机抓取证明。
 */
class GenAiMetricBucketsTest {

    private static final ConfigurableEnvironment ENV = load();

    /** 四条自带 SLO 边界的指标：时长、首字等待、两条 token 分布。 */
    private static final List<String> METRICS_WITH_SLO = List.of(
            "gen_ai.client.inference.duration",
            "gen_ai.client.inference.time_to_first_chunk",
            "gen_ai.client.inference.operation.input_tokens",
            "gen_ai.client.inference.operation.output_tokens");

    @Test
    @DisplayName("四条指标都不配百分位直方图：配了就是两套桶并集")
    void noGeneratedBucketsConfigured() {
        assertThat(configured(METRICS_WITH_SLO, "percentiles-histogram."))
                .as("并集会把一条时长指标从 13 条撑到 285 条（le 到 4.2E18 秒），p95/p99 反而算不出来")
                .isEmpty();
    }

    @Test
    @DisplayName("四条指标都不配客户端分位数：Prometheus 抓取不读它")
    void noClientSidePercentilesConfigured() {
        assertThat(configured(METRICS_WITH_SLO, "percentiles."))
                .as("开了也一条 quantile 序列都不出，只会让人以为 p95 有地方可查")
                .isEmpty();
    }

    /**
     * 这些指标里配了某个 distribution 子键的，把完整键名收回来。
     *
     * <p>按"键在不在"判而不是"值是不是 true"：这里要的状态是根本没配，配成 false 也是多余的一行。
     */
    private static List<String> configured(List<String> metrics, String subKey) {
        return metrics.stream()
                .map(metric -> "management.metrics.distribution." + subKey + metric)
                .filter(key -> ENV.getProperty(key) != null)
                .toList();
    }

    /**
     * 读仓库里那份 application.yml。
     *
     * <p>摘掉进程环境变量：验的是仓库里那份 yml 配成什么，不能被 shell 里的 .env 影响。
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
