package io.github.claw4j.observability;

import io.github.claw4j.domain.port.PromptArchive;
import io.micrometer.observation.Observation;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 让"两次答案不一样"可归因的三样东西（ADR-0063）：提示词摘要、工具清单摘要、整份提示词存档。
 *
 * <p>它们都不是内容，是**判据**：输入一样不一样、这一轮给了哪些工具、被截断的那一段去哪了。
 * 前两样不看 {@code capture-content}——关掉内容捕获之后，它们是唯一还答得出来的。
 */
class PromptReplayTest {

    @Test
    @DisplayName("同一份提示词同一个哈希，换一个字就变")
    void digestIsStableAndFollowsInput() {
        String first = LlmContentObservationHandler.digest("你好，介绍一下退货政策");
        String again = LlmContentObservationHandler.digest("你好，介绍一下退货政策");
        String changed = LlmContentObservationHandler.digest("你好，介绍一下换货政策");

        assertThat(first).hasSize(16).isEqualTo(again);
        assertThat(changed)
                .as("差一个字就该不一样，否则它判不出「上下文变了没有」")
                .isNotEqualTo(first);
    }

    @Test
    @DisplayName("工具清单变了摘要跟着变；有没有排序也不影响")
    void toolDigestFollowsTheToolSet() {
        String twoTools = LlmContentObservationHandler.toolsDigestOf(promptWithTools("querySales", "readFile"));
        String sameTwoShuffled = LlmContentObservationHandler.toolsDigestOf(
                promptWithTools("readFile", "querySales"));
        String oneTool = LlmContentObservationHandler.toolsDigestOf(promptWithTools("querySales"));
        String none = LlmContentObservationHandler.toolsDigestOf(new Prompt("没有工具的提示词"));

        assertThat(twoTools).isEqualTo(sameTwoShuffled);
        assertThat(oneTool).isNotEqualTo(twoTools);
        assertThat(none)
                .as("空串的摘要读的人认不出来，而「这一轮没有任何工具」本身就是一条信息")
                .isEqualTo("none");
    }

    @Test
    @DisplayName("被截断时才存，存的是整份")
    void archiveWritesFullPromptWhenTruncated() {
        RecordingArchive sink = new RecordingArchive();
        LlmContentObservationHandler handler = handler(sink);
        String full = "长".repeat(5000);

        handler.archiveForReplay(contextWith("exec-1"), full);

        assertThat(sink.stored).hasSize(1);
        assertThat(sink.stored.get(0)).contains("exec-1").contains(full);
    }

    @Test
    @DisplayName("短提示词不存：span 里已经有全文了")
    void shortPromptIsNotArchived() {
        RecordingArchive sink = new RecordingArchive();

        handler(sink).archiveForReplay(contextWith("exec-2"), "短提示词");

        assertThat(sink.stored)
                .as("再存一遍只是把同一段业务文本多暴露一处，而暴露面要付代价")
                .isEmpty();
    }

    @Test
    @DisplayName("没有编号不存：存了也取不回来")
    void promptWithoutExecutionIdIsNotArchived() {
        RecordingArchive sink = new RecordingArchive();

        handler(sink).archiveForReplay(new Observation.Context(), "长".repeat(5000));

        assertThat(sink.stored).isEmpty();
    }

    @Test
    @DisplayName("存档写失败不影响回答")
    void archiveFailureDoesNotThrow() {
        PromptArchive failing = (executionId, prompt) -> {
            throw new IllegalStateException("库连不上");
        };

        handler(failing).archiveForReplay(contextWith("exec-3"), "长".repeat(5000));
    }

    // ---- 夹具 ----

    private LlmContentObservationHandler handler(PromptArchive archive) {
        return new LlmContentObservationHandler(null, null, true, false,
                ObservabilityProperties.defaults(), () -> archive);
    }

    private static Observation.Context contextWith(String executionId) {
        Observation.Context context = new Observation.Context();
        context.put(LlmContentObservationHandler.EXECUTION_KEY, executionId);
        return context;
    }

    private static Prompt promptWithTools(String... names) {
        List<ToolCallback> callbacks = new ArrayList<>();
        for (String name : names) {
            ToolDefinition definition = mock(ToolDefinition.class);
            when(definition.name()).thenReturn(name);
            ToolCallback callback = mock(ToolCallback.class);
            when(callback.getToolDefinition()).thenReturn(definition);
            callbacks.add(callback);
        }
        return new Prompt(List.of(), ToolCallingChatOptions.builder().toolCallbacks(callbacks).build());
    }

    /** 记下"存了什么"，用它代替真库：这一层要验的是判断，不是 SQL。 */
    private static final class RecordingArchive implements PromptArchive {

        private final List<String> stored = new ArrayList<>();

        @Override
        public void archive(String executionId, String prompt) {
            stored.add(executionId + "|" + prompt);
        }
    }
}
