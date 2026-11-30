package io.github.claw4j.model.usage;

import org.springframework.ai.chat.metadata.Usage;

/**
 * 供应商管理的缓存命中了多少输入 token。
 *
 * <p>两个来源，优先级固定：框架的 {@link Usage#getCacheReadInputTokens()} 先看（OpenAI 适配器会填），
 * 它没填再看厂商原生 usage（DeepSeek 放在 {@code promptTokensDetails.cachedTokens}）。
 *
 * <p>为什么不各算各的：这个判断在两处用得上——记账层（{@code claw4j.model.tokens}，带 route）
 * 与指标层（{@code gen_ai.client.inference.usage.cache_read.input_tokens}，带模型名）。
 * 抄两份的后果是某天只给一处补了新厂商，另一处静默少算。
 */
public final class CacheUsage {

    private CacheUsage() {
    }

    /**
     * 命中数。
     *
     * @param usage 框架的 usage，可为 null
     * @return 命中数；取不到时为 null（不估算、不写 0）
     */
    public static Long readInputTokens(Usage usage) {
        if (usage == null) {
            return null;
        }
        Long reported = usage.getCacheReadInputTokens();
        if (reported != null) {
            return reported;
        }
        return deepseekCachedTokens(usage);
    }

    /**
     * DeepSeek 把命中数放在原生 usage 里，框架的 {@code getCacheReadInputTokens()} 不会填。
     *
     * @param usage 框架的 usage
     * @return 命中数；不是 DeepSeek 的响应或字段缺失时为 null
     */
    private static Long deepseekCachedTokens(Usage usage) {
        if (usage.getNativeUsage() instanceof org.springframework.ai.deepseek.api.DeepSeekApi.Usage deep) {
            var details = deep.promptTokensDetails();
            if (details != null && details.cachedTokens() != null) {
                return details.cachedTokens().longValue();
            }
        }
        return null;
    }
}
