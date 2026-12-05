package io.github.claw4j.exec;

import io.github.claw4j.domain.ContextKeys;
import io.github.claw4j.domain.principal.Elevation;
import io.github.claw4j.domain.principal.Principal;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.model.tool.ToolCallConfirmationRequiredException;
import org.springframework.ai.model.tool.ToolCallLimitExceededException;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.execution.ToolExecutionException;
import org.springframework.ai.tool.metadata.ToolMetadata;

import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * 给 exec 这三个工具绑一层调用上下文：这次调用是谁在问、属于哪段对话（票 05）。
 *
 * <p>为什么包在工具回调上：{@code ToolContext} 是<b>每一次调用</b>的，而判定发生在后端的
 * {@code run} 里，那里拿不到它。装配期只有一个后端实例，做不到"每轮一个"；回调与后端在同一次
 * 同步调用里，也没有流式换线程的问题。所以上下文由这一层放进 {@link ExecCallContext}，
 * 端口再从那里读。
 *
 * <p>单参重载不绑：那条路上框架没给上下文，绑一份空的等于告诉端口"这个人没有名字"，
 * 而端口该知道的正是"没人告诉我这是谁"。
 *
 * @see ExecCallContext
 */
public final class ExecContextToolCallback implements ToolCallback {

    private final ToolCallback delegate;

    /**
     * 包一层。
     *
     * @param delegate 被包的工具，必填
     */
    public ExecContextToolCallback(ToolCallback delegate) {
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
        return unwrapped(() -> delegate.call(toolInput));
    }

    @Override
    public String call(String toolInput, ToolContext toolContext) {
        return ExecCallContext.with(contextOf(toolContext, toolInput),
                () -> unwrapped(() -> delegate.call(toolInput, toolContext)));
    }

    /**
     * 调一次被包的工具，把「这一轮到此为止」的信号从反射层的包装里放出来。
     *
     * <p><b>为什么必须有这一层</b>：{@code @Tool} 方法是被 {@code MethodToolCallback} 反射调用的，
     * 它把方法里抛的<em>任何</em> {@code Exception} 都包成 {@code ToolExecutionException}
     * （{@code MethodToolCallback.java:192}）。而工具调用管理器接住 {@code ToolExecutionException}
     * 之后是把它<b>转成一条工具结果</b>交给模型——于是停止信号变成了"再想一次"的邀请：
     * 模型有了第二次发言机会，用户看到的是框架那句 {@code Tool call limit (1) exceeded for tool 'Bash'}。
     *
     * <p>所以判定要在这里做，而不是在抛出点：抛出点在里面（{@code SandboxedExecBackend}），
     * 它无权决定外层怎么包装；这一层是生产链路里第一处"我们自己的、又在包装之外"的代码。
     *
     * @param body 真正的那次调用
     * @return 工具结果
     */
    private static String unwrapped(Supplier<String> body) {
        try {
            return body.get();
        }
        catch (ToolExecutionException wrapped) {
            // 只认「循环该停」这一族：预算超限与转人工都要停，其余（真失败、参数错）仍按工具结果走。
            // 转人工在 2.1 用的是官方信号 ToolCallConfirmationRequiredException；预算超限那条留着，
            // 因为工具调用上限仍是本仓库自己的机制（ADR 未变）。
            if (wrapped.getCause() instanceof ToolCallLimitExceededException stop) {
                throw stop;
            }
            if (wrapped.getCause() instanceof ToolCallConfirmationRequiredException pause) {
                throw pause;
            }
            throw wrapped;
        }
    }

    /**
     * 从框架的工具上下文里取这几样。
     *
     * <p>身份取不到时整份上下文为 {@code null}，而不是拼一份只有会话的：审批要回答"批给谁"，
     * 没有答案时那条请求本来就不该存在。
     *
     * <p>工具名与参数原文一起带上：审批行记的是工具名（不该由端口写死一个），而审计里那一行要拿
     * 参数指纹与审批编号配对——指纹只有在看得见参数原文的地方才算得出来。
     *
     * @param toolContext 框架给的上下文，可以为 {@code null}
     * @param toolInput 模型给的参数原文，可以为 {@code null}
     * @return 这次调用的上下文；没有身份时为 {@code null}
     */
    private ExecCallContext contextOf(ToolContext toolContext, String toolInput) {
        if (toolContext == null) {
            return null;
        }
        Map<String, Object> values = toolContext.getContext();
        if (!(values.get(ContextKeys.PRINCIPAL) instanceof Principal principal)
                || principal.userId() == null || principal.userId().isBlank()) {
            return null;
        }
        return new ExecCallContext(principal,
                text(values, ChatMemory.CONVERSATION_ID),
                text(values, ContextKeys.CHANNEL),
                text(values, ContextKeys.CHAT_REF),
                text(values, ContextKeys.EXECUTION_ID),
                // 提权档由对话那一层写进来（/elevated）；读不出来就是不提权，不猜。
                Elevation.parse(text(values, ContextKeys.ELEVATION)).orElse(Elevation.OFF),
                getToolDefinition().name(),
                toolInput,
                // 只有框架替模型执行的那一趟才带（ADR-0053 裁决 2）：模型发起的调用里没有这个键，
                // 端口读到 null 就知道"还要问一次"。
                text(values, ContextKeys.APPROVAL_ID));
    }

    private static String text(Map<String, Object> values, String key) {
        Object value = values.get(key);
        return value instanceof String text && !text.isBlank() ? text : null;
    }
}
