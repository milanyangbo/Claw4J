package io.github.claw4j.model.observation;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 取推理这一段：认框架的通用口径，不认某一家模型的消息子类。
 *
 * <p>为什么这几条值得单测：流式每帧都要调它，而"这一帧没有推理"与"推理是空的"在这里
 * 必须分得开——前者不发事件，后者也不发，但原因不同；把它弄成空串的话，页面上会出现
 * 一条看不见的气泡。
 */
class ModelReasoningTest {

    @Test
    @DisplayName("普通 AssistantMessage 带 ReasoningPart 就能取到：不认 DeepSeek 那个类")
    void readsReasoningThroughTheFrameworkAccessor() {
        ChatResponse response = response(AssistantMessage.builder()
                .reasoning(ReasoningPart.of("先看两份明细，再比单号"))
                .content("好")
                .build());

        assertThat(ModelReasoning.of(response))
                .as("2.1 的推理挂在 ReasoningPart 上，用通用访问器取")
                .isEqualTo("先看两份明细，再比单号");
    }

    @Test
    @DisplayName("没给原文但给了摘要时取摘要：只给摘要的那家也要看得到")
    void fallsBackToTheSummary() {
        ChatResponse response = response(AssistantMessage.builder()
                .reasoning(new ReasoningPart(null, "核对两份明细的差额", null, java.util.Map.of()))
                .content("好")
                .build());

        assertThat(ModelReasoning.of(response)).isEqualTo("核对两份明细的差额");
    }

    @Test
    @DisplayName("没有推理就是 null，不是空串")
    void absentReasoningIsNull() {
        assertThat(ModelReasoning.of(response(new AssistantMessage("好"))))
                .as("这一帧没有推理——「没有」不能变成「空」，否则页面会多出空气泡")
                .isNull();
        assertThat(ModelReasoning.of(null)).isNull();
    }

    private static ChatResponse response(AssistantMessage message) {
        return ChatResponse.builder()
                .generations(List.of(new Generation(message)))
                .build();
    }
}
