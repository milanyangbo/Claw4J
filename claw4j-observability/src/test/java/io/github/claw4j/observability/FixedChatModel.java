package io.github.claw4j.observability;

import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/**
 * 固定文本的模型桩。它只做两件事：把预设文本交出去，把收到的 Prompt 留下来。
 *
 * <p><b>与 {@code claw4j-agent} 里那份是两份文件，这是模块边界逼的</b>（ADR-0056）：
 * 那个类有 7 个 agent 测试在用，搬不动；而模块之间的测试 classpath 不共享，
 * 所以本模块要自己有一份。两份都是「假模型」，逻辑一样，改了一边记得看另一边。
 *
 * <p>没有做成 Maven 的 test-jar 发布：为 90 行测试替身配一套 `test-jar` 打包，
 * 换来的是每个模块多一条构建边和一个要维护的坐标——代价比抄一份大。
 */
public class FixedChatModel implements ChatModel {

    private final List<Prompt> prompts = new CopyOnWriteArrayList<>();

    private final Function<Prompt, ChatResponse> onCall;

    private final ToolCallingChatOptions options = ToolCallingChatOptions.builder()
            .model("fixed-model")
            .temperature(0.0)
            .build();

    public FixedChatModel(String text) {
        this(prompt -> reply(text));
    }

    public FixedChatModel(Function<Prompt, ChatResponse> onCall) {
        this.onCall = onCall;
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        prompts.add(prompt);
        return onCall.apply(prompt);
    }

    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
        prompts.add(prompt);
        return Flux.just(onCall.apply(prompt));
    }

    @Override
    public ChatOptions getOptions() {
        return options;
    }

    /** 收到的提示词，按调用顺序。数量就是「模型被调了几次」。 */
    public List<Prompt> prompts() {
        return List.copyOf(prompts);
    }

    private static ChatResponse reply(String text) {
        return ChatResponse.builder()
                .generations(List.of(new Generation(new AssistantMessage(text))))
                .build();
    }
}
