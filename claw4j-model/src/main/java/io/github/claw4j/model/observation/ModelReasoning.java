package io.github.claw4j.model.observation;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.model.ChatResponse;

import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 从模型响应里取「思维链」。
 *
 * <p>取法跟着框架走：Spring AI 2.1 把推理建模成 {@link ReasoningPart}，挂在
 * {@link AssistantMessage#getReasoning()} 上，供应商的差异（DeepSeek 的
 * {@code reasoning_content}、Anthropic 的签名块）由各自的适配器收进这一份 parts。
 * 这里不再 {@code instanceof DeepSeekAssistantMessage}——那个类在 2.1.0 已标
 * {@code forRemoval}，而「这个部署用的是哪家模型」本来也不该写进取推理的代码。
 *
 * <p>流式逐帧调用是有效的：DeepSeek 适配器每帧都把增量推理放进
 * {@code ReasoningPart}（源码注释写明 "a streamed reasoning delta is often a single
 * whitespace or newline token that must be kept"），所以这里拿到的是增量，不是累积。
 *
 * <p>取不到就是 null，不补空串——「这家不返回思维链」与「返回了空」是两件事。
 */
public final class ModelReasoning {

    private ModelReasoning() {
    }

    /**
     * 取这一帧响应的思维链。
     *
     * <p>{@code text} 为空时退回 {@code summary}：有的供应商只给摘要，那也是给人看的推理，
     * 丢掉它等于这家模型永远看不到推理。两个都没有才是 null。
     *
     * @param response 模型响应，可为 null（流式的空帧、非流式的失败都可能是 null）
     * @return 推理原文；这一帧没有时为 null
     */
    public static String of(ChatResponse response) {
        if (response == null || response.getResult() == null) {
            return null;
        }
        AssistantMessage output = response.getResult().getOutput();
        if (output == null) {
            return null;
        }
        List<ReasoningPart> reasoning = output.getReasoning();
        if (reasoning.isEmpty()) {
            return null;
        }
        String text = join(reasoning, true);
        if (text != null) {
            return text;
        }
        return join(reasoning, false);
    }

    /**
     * 把各段推理拼起来。
     *
     * @param parts 推理段
     * @param preferText true 取 {@code text}，false 取 {@code summary}
     * @return 拼好的串；全为空时返回 null
     */
    private static String join(List<ReasoningPart> parts, boolean preferText) {
        String joined = parts.stream()
                .map(part -> preferText ? part.text() : part.summary())
                .filter(Objects::nonNull)
                .filter(value -> !value.isEmpty())
                .collect(Collectors.joining());
        return joined.isEmpty() ? null : joined;
    }
}
