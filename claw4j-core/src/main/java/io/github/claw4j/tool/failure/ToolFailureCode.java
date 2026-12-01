package io.github.claw4j.tool.failure;

/**
 * 工具失败的四种种类，以及"能不能再试一次"（ADR-0058 票 02）。
 *
 * <p>取值与审计的 {@code AuditErrorCode} 逐字相同（{@code tool_timed_out} / {@code tool_cancelled} /
 * {@code tool_blocked} / {@code tool_failed}）：同一件事在流水里叫一个名、在模型眼前叫另一个名，
 * 事后对不上。两处各有一份枚举是因为分层——审计在 governance，这里是 core，模型看到的那一侧
 * 不该依赖审计模块；一致性由 {@code ToolFailureCodeTest} 扫字符串钉住。
 *
 * <p>{@code retryable} 是给模型的建议，不是承诺：真正拦重试的是调用次数上限与审批闸。
 */
public enum ToolFailureCode {

    /** 超时：等一会儿再试可能就好了。 */
    TIMED_OUT("tool_timed_out", true),

    /** 被打断或取消：多半是上游取消，重试意义不大，但不算"这条命令本身的错"。 */
    CANCELLED("tool_cancelled", true),

    /** 被拦下：没有权限、策略不许、审批没过。换个说法或去要权限，别原样重试。 */
    BLOCKED("tool_blocked", false),

    /** 其余失败：参数错、下游报错、代码抛异常。默认不给"可重试"——猜错方向的代价比不试更大。 */
    FAILED("tool_failed", false);

    private final String code;

    private final boolean retryable;

    ToolFailureCode(String code, boolean retryable) {
        this.code = code;
        this.retryable = retryable;
    }

    /**
     * 落库与回给模型用的那个词。
     *
     * @return 例如 {@code tool_timed_out}
     */
    public String code() {
        return this.code;
    }

    /**
     * 是否建议再试一次。
     *
     * @return 建议重试时为 true
     */
    public boolean retryable() {
        return this.retryable;
    }
}
