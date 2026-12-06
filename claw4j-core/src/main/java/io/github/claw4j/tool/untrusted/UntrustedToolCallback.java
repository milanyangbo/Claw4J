package io.github.claw4j.tool.untrusted;

import io.github.claw4j.domain.untrusted.ExternalContent;
import io.github.claw4j.domain.untrusted.Suspicion;
import io.github.claw4j.text.CredentialScrubber;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;

import java.util.Locale;
import java.util.Objects;

/**
 * 给工具返回值贴来源：包装（外部内容）或只净化特殊 token（所有工具）。
 *
 * <p>为什么是装饰器而不是改库：{@link ToolCallback} 只有两个方法要看（{@code getToolDefinition()} 与
 * {@code call}），包一层不用碰社区包的类，也不用给每个 provider 写一遍。
 *
 * <p>两种模式的差别只在一处：
 *
 * <ul>
 *   <li>{@link #wrapping}：加随机 id 边界与来源行。用于网页、搜索、脚本、知识库、子 Agent——
 *       这些内容的"从哪来"必须让模型看见。</li>
 *   <li>{@link #sanitizing}：只把模型特殊 token 换成占位符，<b>不加任何标记</b>。用于"所有工具"，
 *       包括按设计不包装的 {@code Read} / {@code Bash} / MCP。这一层比 OpenClaw 严：
 *       它的特殊 token 净化只作用于被包装的内容。</li>
 * </ul>
 *
 * <p>两层叠加是安全的：{@link #sanitizing} 发现内容已经被包过（有合法 id 的边界）就原样放行——
 * 否则它会把人家的边界当伪造标记清掉。
 */
public final class UntrustedToolCallback implements ToolCallback {

    private static final Logger log = LoggerFactory.getLogger(UntrustedToolCallback.class);

    /** 可疑度命中计数。tag 只有两维：来源与档，基数 4×3=12（ADR-0050）。 */
    static final String SUSPICION_METRIC = "claw4j.untrusted.suspicion";

    private final ToolCallback delegate;

    private final ExternalContent.Source source;

    private final boolean withWarning;

    /**
     * 计数用；为 {@code null} 表示这个装配没接度量（测试、只跑工具的 CLI）：只打日志，照常工作。
     */
    private final MeterRegistry meters;

    private UntrustedToolCallback(ToolCallback delegate, ExternalContent.Source source, boolean withWarning,
                                  MeterRegistry meters) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.source = source;
        this.withWarning = withWarning;
        this.meters = meters;
    }

    /**
     * 包装：内容进上下文之前加边界与来源行。
     *
     * @param delegate 原工具
     * @param source 来源标签
     * @param withWarning 是否带边界提示句。web_search 不带（与 OpenClaw 一致），其余带
     * @param meters 计数用；可以为 null
     * @return 包装过的工具
     */
    public static ToolCallback wrapping(ToolCallback delegate, ExternalContent.Source source,
                                        boolean withWarning, MeterRegistry meters) {
        return new UntrustedToolCallback(delegate, Objects.requireNonNull(source, "source"), withWarning, meters);
    }

    /**
     * 只净化特殊 token，不贴来源。
     *
     * @param delegate 原工具
     * @return 净化过的工具
     */
    public static ToolCallback sanitizing(ToolCallback delegate) {
        return new Sanitizing(delegate);
    }

    /**
     * 穿透这一层装饰器，拿到里面那个工具（票 19）。
     *
     * <p>给收集侧用：判断"这份清单是不是已经被包过"，必须能穿过装饰器看懂里面。
     * 只看最外层的类型会漏——{@code Sanitizing(MeteredToolCallback(…))} 的最外层是净化器，
     * 收集侧于是又包一层计量，同一次调用就写两遍审计。
     *
     * @param callback 任意工具回调
     * @return 里面的那个；这一层不是装饰器时返回 {@code null}
     */
    public static ToolCallback unwrap(ToolCallback callback) {
        if (callback instanceof Sanitizing sanitizing) {
            return sanitizing.delegate;
        }
        if (callback instanceof UntrustedToolCallback untrusted) {
            return untrusted.delegate;
        }
        return null;
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return delegate.getToolDefinition();
    }

    @Override
    public ToolMetadata getToolMetadata() {
        return delegate.getToolMetadata();
    }

    @Override
    public String call(String toolInput) {
        return wrap(delegate.call(toolInput));
    }

    @Override
    public String call(String toolInput, ToolContext toolContext) {
        return wrap(delegate.call(toolInput, toolContext));
    }

    private String wrap(String result) {
        if (result == null || result.isEmpty()) {
            return result;
        }
        report(ExternalContent.suspicion(result));
        return ExternalContent.wrap(result, source, withWarning);
    }

    /**
     * 把可疑度记下来：计数进指标，分档决定日志级别。**不改变返回值**（ADR-0050 裁决三）。
     *
     * <p>0 分不打日志：那是绝大多数调用，每次工具往返写一行"没有可疑"只是噪声，
     * 而噪声会让真正的 warn 被淹没。
     *
     * @param suspicion 打分结果
     */
    private void report(Suspicion suspicion) {
        if (suspicion.score() == 0) {
            return;
        }
        String sourceTag = source.name().toLowerCase(Locale.ROOT);
        if (meters != null) {
            meters.counter(SUSPICION_METRIC, "source", sourceTag, "level", suspicion.level().tag()).increment();
        }
        if (suspicion.level() == Suspicion.Level.HIGH) {
            log.warn("外部内容可疑度高：source={} 分={} 信号={}", sourceTag, suspicion.score(), suspicion.signals());
        } else {
            log.debug("外部内容可疑：source={} 分={} 信号={}", sourceTag, suspicion.score(), suspicion.signals());
        }
    }

    /** 只净化特殊 token 的那一支。没有来源，也没有指标——它不该改变任何语义。 */
    private static final class Sanitizing implements ToolCallback {

        private final ToolCallback delegate;

        private Sanitizing(ToolCallback delegate) {
            this.delegate = Objects.requireNonNull(delegate, "delegate");
        }

        @Override
        public ToolDefinition getToolDefinition() {
            return delegate.getToolDefinition();
        }

        @Override
        public ToolMetadata getToolMetadata() {
            return delegate.getToolMetadata();
        }

        @Override
        public String call(String toolInput) {
            return clean(delegate.call(toolInput));
        }

        @Override
        public String call(String toolInput, ToolContext toolContext) {
            return clean(delegate.call(toolInput, toolContext));
        }

        private String clean(String result) {
            // 凭证先抹：包过边界的内容里也可能带着令牌，而这一层是所有工具唯一的共同出口
            // （ADR-0075 裁决二）。抹在包装之前，边界标记本身不会被碰到。
            String scrubbed = CredentialScrubber.scrub(result);
            if (scrubbed == null || scrubbed.isEmpty() || ExternalContent.isWrapped(scrubbed)) {
                return scrubbed;
            }
            return ExternalContent.sanitize(scrubbed);
        }
    }
}
