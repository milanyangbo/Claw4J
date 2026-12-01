package io.github.claw4j.tool.failure;

import io.github.claw4j.exec.ApprovalPendingStop;
import org.springframework.ai.tool.execution.ToolExecutionException;
import org.springframework.ai.tool.execution.ToolExecutionExceptionProcessor;

/**
 * 把工具异常翻成"带种类的工具结果"再交给模型（ADR-0058 票 02）。
 *
 * <p>缝在哪：{@code ToolCallingManager} 只接住 {@link ToolExecutionException}，然后交给这个接口；
 * 默认实现返回 {@code getMessage()}。本仓自己按 builder 拼 manager（{@code ToolCallBudget}），
 * 那里本来就能配这个处理器——只是原先没配，于是走了默认那条"一句话"的路。
 *
 * <p>一条例外必须原样透传：{@link ApprovalPendingStop}。它不是失败，是"已经提交审批、等人点"，
 * 文案由审批那一侧写好了（说清编号与去哪点），这里再包一层只会让模型把"等着"读成"出错了"。
 */
public final class ExplicitToolFailureProcessor implements ToolExecutionExceptionProcessor {

    /** 审批那条没有文案时的兜底，宁可说清"在等人"也不要说成失败。 */
    private static final String PENDING_FALLBACK = "这次调用已经提交人工审批，正在等待批准。";

    @Override
    public String process(ToolExecutionException exception) {
        Throwable root = exception == null ? null
                : exception.getCause() == null ? exception : exception.getCause();
        for (Throwable current = root; current != null && current != current.getCause();
                current = current.getCause()) {
            if (current instanceof ApprovalPendingStop pending) {
                String text = pending.getMessage();
                return text == null || text.isBlank() ? PENDING_FALLBACK : text;
            }
        }
        return ToolFailure.of(root).toModelText();
    }
}
