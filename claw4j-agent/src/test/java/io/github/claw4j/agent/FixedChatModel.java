package io.github.claw4j.agent;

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
 * 断言的对象（链、预算、工具、结束信号）都不在它身上，所以它可以是假的。
 *
 * <p>2026-11-30 从 {@code ChatPipelineTest} 里搬出来单独立文件：它被 7 个测试类用着，
 * 却藏在一个 1100 行的测试类末尾——想找一个"假模型"得先知道它住在别人家。
 * 搬出来之后 {@code observability.quality} 那个包也能用（原来是包内可见，跨包看不见），
 * 于是那里自己写的那份 26 行 {@code StubModel} 一起删了。
 *
 * <p>它自己拼 {@code ChatResponse}（{@link #reply}），不再回头调某个测试类的静态方法：
 * 替身依赖测试类，等于把"谁都能改"的东西当成了契约。
 */
public class FixedChatModel implements ChatModel {

    private final List<Prompt> prompts = new CopyOnWriteArrayList<>();

    private final Function<Prompt, ChatResponse> onCall;

    private final Function<Prompt, Flux<ChatResponse>> onStream;

    private final ToolCallingChatOptions options = ToolCallingChatOptions.builder()
            .model("fixed-model")
            .temperature(0.0)
            .build();

    public FixedChatModel(String text) {
        this(prompt -> reply(text), List.of(text));
    }

    public FixedChatModel(Function<Prompt, ChatResponse> onCall) {
        this(onCall, List.of());
    }

    public FixedChatModel(Function<Prompt, ChatResponse> onCall, List<String> onStream) {
        this.onCall = onCall;
        this.onStream = prompt -> Flux.fromIterable(onStream).map(FixedChatModel::reply);
    }

    /**
     * 流式块由调用方决定。鉴权要验"流式路径上看到工具调用怎么办"，
     * 而 {@link #FixedChatModel(Function, List)} 只会流纯文本，看见工具调用这条路根本走不到。
     */
    public FixedChatModel(Function<Prompt, ChatResponse> onCall, Function<Prompt, Flux<ChatResponse>> onStream) {
        this.onCall = onCall;
        this.onStream = onStream;
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        prompts.add(prompt);
        return onCall.apply(prompt);
    }

    @Override
    public Flux<ChatResponse> stream(Prompt prompt) {
        prompts.add(prompt);
        return onStream.apply(prompt);
    }

    @Override
    public ChatOptions getOptions() {
        return options;
    }

    /** 收到的提示词，按调用顺序。数量就是"模型被调了几次"。 */
    public List<Prompt> prompts() {
        return List.copyOf(prompts);
    }

    private static ChatResponse reply(String text) {
        return ChatResponse.builder()
                .generations(List.of(new Generation(new AssistantMessage(text))))
                .build();
    }
}
