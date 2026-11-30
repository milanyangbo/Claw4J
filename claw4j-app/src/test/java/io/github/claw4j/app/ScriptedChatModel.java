package io.github.claw4j.app;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import reactor.core.publisher.Flux;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;

/**
 * 脚本模型：按顺序交出预先写好的回答，把收到的提示词留成文本。
 *
 * <p>两种写法对应两种前提：{@link #ScriptedChatModel(String...)} 只给答案文字，
 * {@link #ScriptedChatModel(ChatResponse...)} 给整份响应（要工具调用、要元数据时用）。
 * {@link #failing(String)} 是"稳定失败源"，失败重试那条链需要它。
 *
 * <p>为什么记提示词：断言"模型被调了几次""最后一次带的是不是拒绝理由"都要读它。
 * 脚本用完还调模型是"这次改动多调了一次"的信号，这时返回一句话而不是 null——
 * 让它在那条断言上显式地红，而不是在别处炸出一句看不懂的 NPE。
 *
 * <p>2026-11-30 由两个文件里的同名内嵌类合成（`ScheduleFlowTest` 收字符串、
 * `ApprovalFlowTest` 收 ChatResponse 并记提示词）。合成之后 {@code BrokenModel} 也变成
 * 这里的一个工厂方法，三份样的东西只剩一份。
 */
final class ScriptedChatModel implements ChatModel {

    private final Deque<ChatResponse> script = new ArrayDeque<>();

    private final List<String> prompts = new ArrayList<>();

    private final String failure;

    private final ToolCallingChatOptions options = ToolCallingChatOptions.builder()
            .model("scripted")
            .temperature(0.0)
            .build();

    ScriptedChatModel(String... answers) {
        this(Arrays.stream(answers).map(ScriptedChatModel::answer).toList(), null);
    }

    ScriptedChatModel(ChatResponse... responses) {
        this(List.of(responses), null);
    }

    private ScriptedChatModel(List<ChatResponse> responses, String failure) {
        script.addAll(responses);
        this.failure = failure;
    }

    /** 每次调用都炸：失败那条链要的就是一个稳定的失败源。 */
    static ScriptedChatModel failing(String message) {
        return new ScriptedChatModel(List.of(), message);
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        prompts.add(textOf(prompt));
        if (failure != null) {
            throw new IllegalStateException(failure);
        }
        ChatResponse next = script.poll();
        return next == null ? answer("（脚本用完了）") : next;
    }

    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
        if (failure != null) {
            prompts.add(textOf(prompt));
            return Flux.error(new IllegalStateException(failure));
        }
        return Flux.just(call(prompt));
    }

    @Override
    public ChatOptions getOptions() {
        return options;
    }

    /** 收到的提示词，按调用顺序。 */
    List<String> prompts() {
        return List.copyOf(prompts);
    }

    private static String textOf(Prompt prompt) {
        StringBuilder text = new StringBuilder();
        for (Message message : prompt.getInstructions()) {
            text.append(message.getText()).append('\n');
        }
        return text.toString();
    }

    private static ChatResponse answer(String text) {
        return ChatResponse.builder()
                .generations(List.of(new Generation(new AssistantMessage(text))))
                .build();
    }
}
