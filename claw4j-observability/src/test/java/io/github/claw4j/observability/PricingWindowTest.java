package io.github.claw4j.observability;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/**
 * 折扣窗口能不能按模型绑定（ADR-0071）。
 *
 * <p>为什么单独立一个类：`GenAiMetricsTest` 已经顶到 26 条方法的上限，而且这两件事本来就该分开测
 * ——那边测"指标名对不对"，这边测"窗口匹配对不对"。
 *
 * <p>要解决的问题：DeepSeek 有错峰价，通义的 embedding 没有。窗口原来只看时刻，于是嵌入在夜里
 * 会按半价算——错的数比没有更坏，所以票 01 当时没敢给嵌入配价。
 */
class PricingWindowTest {

    /** 周一 00:30 UTC：在下面那个 off-peak 的两段里，必然命中。 */
    private static final Instant OFF_PEAK = Instant.parse("2026-11-30T00:30:00Z");

    /** 周一 02:00 UTC：工作日的高峰窗口，不命中。 */
    private static final Instant PEAK = Instant.parse("2026-11-30T02:00:00Z");

    @Test
    @DisplayName("绑了名单的窗口只对名单里的模型打折，嵌入按标价（ADR-0071）")
    void windowOnlyAppliesToListedModels() {
        ObservabilityProperties props = properties(offPeak(List.of("deepseek-flash")), 0.5);

        assertThat(props.costOf("deepseek-flash", 1_000_000, 0, 0, OFF_PEAK))
                .as("名单里有它：错峰半价")
                .hasValueCloseTo(0.15, within(1e-12));
        assertThat(props.costOf("text-embedding-v4", 1_000_000, 0, 0, OFF_PEAK))
                .as("名单里没有它：按标价。绑不绑模型就是这一条的全部意义——"
                        + "通义 embedding 没有错峰价，跟着减半等于每晚凭空便宜一半")
                .hasValueCloseTo(0.07, within(1e-12));
        assertThat(props.costOf("deepseek-flash", 1_000_000, 0, 0, PEAK))
                .as("高峰时段两边都不打折，用来确认上面那条不是「窗口整个失效了」")
                .hasValueCloseTo(0.30, within(1e-12));
    }

    @Test
    @DisplayName("不写 models 的窗口对所有模型生效：与加这个字段之前完全一样（ADR-0071）")
    void windowWithoutModelsAppliesToEverything() {
        ObservabilityProperties props = properties(offPeak(List.of()), 0.5);

        assertThat(props.costOf("text-embedding-v4", 1_000_000, 0, 0, OFF_PEAK))
                .as("空名单 = 全部：老配置一个字不改，行为不该变")
                .hasValueCloseTo(0.035, within(1e-12));
    }

    @Test
    @DisplayName("窗口点名了价格表里没有的模型：构造期就抛，别等到账单（ADR-0071）")
    void unknownModelInWindowFailsAtStartup() {
        assertThatThrownBy(() -> properties(offPeak(List.of("deepseek-flahs")), 0.5))
                .as("拼错一个名字不会报错，只会让这一档永远不匹配——症状是账单一倍，没人会想到配置")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("off-peak")
                .hasMessageContaining("deepseek-flahs")
                .hasMessageContaining("deepseek-flash");
    }

    /** off-peak 两段：工作日 00:00–01:00 与周末整天。只取足以区分的那两段。 */
    private static ObservabilityProperties.PricingWindow offPeak(List<String> models) {
        return new ObservabilityProperties.PricingWindow("off-peak", 0.5, List.of(
                new ObservabilityProperties.PricingWindow.UtcRange(
                        List.of(DayOfWeek.MONDAY, DayOfWeek.TUESDAY, DayOfWeek.WEDNESDAY,
                                DayOfWeek.THURSDAY, DayOfWeek.FRIDAY),
                        LocalTime.MIDNIGHT, LocalTime.of(1, 0)),
                new ObservabilityProperties.PricingWindow.UtcRange(
                        List.of(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY), LocalTime.MIDNIGHT, null)),
                models);
    }

    /**
     * 两个模型各一档价：chat 与嵌入。错峰窗口挂在哪一个上由调用方给。
     *
     * @param window 错峰窗口
     * @param factor 不读，只为让调用处显式写出"这条用例假设的因子是 0.5"
     * @return 配置
     */
    private static ObservabilityProperties properties(ObservabilityProperties.PricingWindow window,
                                                      @SuppressWarnings("unused") double factor) {
        return new ObservabilityProperties(true, "", "claw4j", 1.0, Duration.ofSeconds(5), 64,
                "", "", true, null, "deepseek",
                Map.of("deepseek-flash", new ObservabilityProperties.ModelPrice(0.30, 1.20, 0.006),
                        "text-embedding-v4", new ObservabilityProperties.ModelPrice(0.07, 0.0, 0.07)),
                List.of(window), null, null, false);
    }
}
