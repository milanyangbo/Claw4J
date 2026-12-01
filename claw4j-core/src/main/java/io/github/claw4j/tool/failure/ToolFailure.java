package io.github.claw4j.tool.failure;

import io.github.claw4j.exec.ExecViolationException;
import io.github.claw4j.text.PiiRedactor;

import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;

/**
 * 一次工具失败，翻译成模型能判别的那三个字段：种类、说明、能不能再试（ADR-0058 票 02）。
 *
 * <p>为什么要有它：框架默认把异常的 {@code getMessage()} 当工具结果回给模型。那句话里没有种类，
 * 于是"超时""被拦""参数错"在模型眼里是同一种东西——它可以等一会儿再试（超时该这么办），
 * 也可以换个说法（被拦该这么办），还可以原样重试三次（两个都不该）。三种反应都符合它的输入。
 *
 * <p>判定顺序有讲究：<b>超时优先于取消</b>。中断经常被包在 IO 异常里，边走边判会把"超时"
 * 记成"取消"，而两者下一步完全不同。
 *
 * <p>{@code retryable} 不单独存一份：它由种类决定，见 {@link #retryable()}。
 * 存副本的写法曾经在 {@code of()} 里跟着每个分支抄一遍字面量，改枚举改不动回给模型的那个值，
 * 而两处不一致不会报错。
 */
public record ToolFailure(ToolFailureCode code, String message) {

    /** 回给模型的原因最多这么长：异常消息里常带整段 SQL 或路径，长了会把上下文吃掉。 */
    private static final int MESSAGE_LIMIT = 300;

    /**
     * 把异常翻成一次失败。
     *
     * @param failure 工具抛出来的东西，可空
     * @return 失败描述；{@code null} 入参按"未知失败"处理
     */
    public static ToolFailure of(Throwable failure) {
        if (failure == null) {
            return new ToolFailure(ToolFailureCode.FAILED, "工具执行失败（没有异常信息）");
        }
        boolean cancelled = false;
        for (Throwable current = failure; current != null && current != current.getCause();
                current = current.getCause()) {
            if (current instanceof TimeoutException
                    || current.getClass().getSimpleName().contains("Timeout")) {
                return new ToolFailure(ToolFailureCode.TIMED_OUT, "工具调用超时，没有拿到结果");
            }
            if (current instanceof CancellationException || current instanceof InterruptedException) {
                cancelled = true;
            }
        }
        if (cancelled) {
            return new ToolFailure(ToolFailureCode.CANCELLED, "工具调用被打断，没有完成");
        }
        if (failure instanceof ExecViolationException || failure instanceof SecurityException) {
            return new ToolFailure(ToolFailureCode.BLOCKED, "这次调用被策略拦下了，原样重试不会通过");
        }
        return new ToolFailure(ToolFailureCode.FAILED, summarize(failure));
    }

    /**
     * 要不要建议模型再试一次。
     *
     * <p>来源只有 {@link ToolFailureCode} 一处：同一个种类在两条路上说两套话，
     * 事后对不上，而这里正是模型据以决定下一步的那个字段。
     *
     * @return 建议重试时为 true
     */
    public boolean retryable() {
        return this.code.retryable();
    }

    /**
     * 回给模型的那段文本。
     *
     * <p>用 JSON 形状而不是一句话：模型按字段读比按语感猜稳，而这一条的用途恰恰是让它"按字段决定下一步"。
     *
     * @return 例如 {@code {"code":"tool_timed_out","retryable":true,"message":"…"}}
     */
    public String toModelText() {
        return "{\"code\":\"" + this.code.code() + "\",\"retryable\":" + retryable()
                + ",\"message\":\"" + escape(this.message) + "\"}";
    }

    /**
     * 异常消息先脱敏再截断。
     *
     * <p>顺序与审批摘要那边同一条理由：反过来会把手机号截成两半，两半都不再匹配规则，
     * 于是掩码失效、前半截原样进了上下文。
     *
     * @param failure 异常
     * @return 能给人看的一句话
     */
    private static String summarize(Throwable failure) {
        String message = failure.getMessage();
        if (message == null || message.isBlank()) {
            message = failure.getClass().getSimpleName();
        }
        return truncate(PiiRedactor.mask(message));
    }

    private static String truncate(String text) {
        return text.length() <= MESSAGE_LIMIT ? text : text.substring(0, MESSAGE_LIMIT - 1) + "…";
    }

    /**
     * 转义成 JSON 字符串里的内容。
     *
     * <p>只处理会破坏形状的那几个字符。不做完整 JSON 编码是刻意的：这里没有 Jackson 依赖，
     * 引入一个只为转义五类字符的库不值得，而漏掉任何一个都会让模型读到半截。
     *
     * @param text 原文
     * @return 能安全嵌进双引号里的文本
     */
    private static String escape(String text) {
        StringBuilder out = new StringBuilder(text.length() + 8);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n', '\r', '\t' -> out.append(' ');
                default -> out.append(c);
            }
        }
        return out.toString();
    }
}
