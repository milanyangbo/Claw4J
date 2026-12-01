package io.github.claw4j.governance.audit;

import io.github.claw4j.domain.ContextKeys;
import io.github.claw4j.domain.principal.Principal;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.model.ToolContext;

/**
 * 从工具上下文组审计事件的作用域与调用编号。
 *
 * <p><b>为什么单独一个类</b>（ADR-0057）：这两件事原先挂在
 * {@code MeteredToolCallback} 上——它写审计事件，顺手把「怎么从上下文读作用域」也写在里面。
 * 但读的一方不止它：审批闸拦下调用时也要写 {@code blocked} 事件，用的是同一个作用域。
 * 计量在 agent、审批在 governance 之后，那两处就只能反向依赖 agent。
 * 把它挪到审计这一侧，两边读同一份定义，方向也就顺了。
 *
 * <p><b>两处各写一份的后果</b>：同一个工具事件在「正常执行」与「被拦下」两条路径上长得不一样，
 * 而这种不一致不会报错，只会让按 agent 过滤时少几行。
 */
public final class ToolCallScopes {

    private ToolCallScopes() {
    }

    /**
     * 这次工具调用的作用域：执行编号、会话键、会话、agent、人、通道。
     *
     * <p>{@code agentId} 从工具上下文读（ADR-0037 票 01）：入口把部署级 agent 名放进去了。读不到时
     * 落 {@code unknown}——那一格空着的话，「这条是哪个 agent 干的」在多 agent 部署里就永远答不了。
     *
     * @param toolContext 工具上下文，可为 null
     * @return 事件作用域
     */
    public static AuditEvent.Scope scopeOf(ToolContext toolContext) {
        if (toolContext == null) {
            return AuditEvent.Scope.empty();
        }
        // 两把会话键（ADR-0037 第三批）：session_key 是会话键（不含段），session_id 是那一段。
        // 工具上下文里两个都在（PromptComposer 塞的 CONVERSATION 与框架的 CONVERSATION_ID）；
        // 子链只塞了后者，那时退回它——它至少能唯一定位这一轮。
        String sessionId = textOf(toolContext, ChatMemory.CONVERSATION_ID);
        String sessionKey = textOf(toolContext, ContextKeys.CONVERSATION);
        return AuditEvent.Scope.of(executionIdOf(toolContext), sessionKey == null ? sessionId : sessionKey,
                sessionId, agentIdOf(toolContext), principalOf(toolContext), channelOf(toolContext));
    }

    /**
     * 从工具上下文读这次调用的编号（票 06）。
     *
     * <p>取不到返回 null，而那在今天是常态：这个键由计量层写进上下文，而审批闸在计量层<b>之外</b>
     * ——被拦下的调用走到那里时键还不存在。这是包装顺序决定的，不是漏传；不为了填这一格去改顺序
     * ——把计量提到最外会让「被审批拒掉」也算进「被调了几次」。
     *
     * @param toolContext 工具上下文，可为 null
     * @return 调用编号；没有时返回 null
     */
    public static String toolCallIdOf(ToolContext toolContext) {
        if (toolContext == null) {
            return null;
        }
        Object value = toolContext.getContext().get(ContextKeys.TOOL_CALL_ID);
        return value instanceof String toolCallId && !toolCallId.isBlank() ? toolCallId : null;
    }

    /** 从工具上下文取一格非空白字符串。 */
    private static String textOf(ToolContext toolContext, String key) {
        Object value = toolContext.getContext().get(key);
        return value instanceof String text && !text.isBlank() ? text : null;
    }

    private static String agentIdOf(ToolContext toolContext) {
        Object value = toolContext.getContext().get(ContextKeys.AGENT_ID);
        return value instanceof String agentId && !agentId.isBlank() ? agentId : null;
    }

    private static String channelOf(ToolContext toolContext) {
        Object value = toolContext.getContext().get(ContextKeys.CHANNEL);
        return value instanceof String channel && !channel.isBlank() ? channel : null;
    }

    private static Principal principalOf(ToolContext toolContext) {
        Object value = toolContext.getContext().get(ContextKeys.PRINCIPAL);
        return value instanceof Principal principal ? principal : null;
    }

    /** 与计划工具那个读法一致：executionId 由入口放进工具上下文，模型点名不了别人的 run。 */
    private static String executionIdOf(ToolContext toolContext) {
        Object value = toolContext.getContext().get(ContextKeys.EXECUTION_ID);
        return value instanceof String executionId && !executionId.isBlank() ? executionId : null;
    }
}
