package io.github.claw4j.governance.audit;

import io.github.claw4j.domain.ContextKeys;
import io.github.claw4j.domain.principal.Principal;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.model.ToolContext;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 两件「纯函数」的规则：从工具上下文读作用域，把异常归成三档结局。
 *
 * <p>都不碰库——它们各自的错法都不是崩溃，而是<b>静默记错</b>：作用域少一格，按 agent 过滤就少几行；
 * 取消记成失败，「这个月超时多少次」这个数就永远是 0。所以这两处值得逐条钉住。
 */
@DisplayName("作用域与结局：两处会静默记错的地方")
class AuditScopesAndOutcomesTest {

    @Test
    @DisplayName("两把会话键都在：会话用 CONVERSATION，那一段用 CONVERSATION_ID")
    void bothSessionKeysAreUsed() {
        AuditEvent.Scope scope = ToolCallScopes.scopeOf(context(Map.of(
                ContextKeys.EXECUTION_ID, "exec-1",
                ContextKeys.CONVERSATION, "feishu:chat-1",
                ChatMemory.CONVERSATION_ID, "session-a",
                ContextKeys.AGENT_ID, "ops",
                ContextKeys.CHANNEL, "feishu",
                ContextKeys.PRINCIPAL, new Principal("zhang"))));

        assertThat(scope.executionId()).isEqualTo("exec-1");
        assertThat(scope.sessionKey()).isEqualTo("feishu:chat-1");
        assertThat(scope.sessionId()).isEqualTo("session-a");
        assertThat(scope.agentId()).isEqualTo("ops");
        assertThat(scope.channel()).isEqualTo("feishu");
        assertThat(scope.requestedBy()).isEqualTo("zhang");
    }

    @Test
    @DisplayName("子链只塞了 CONVERSATION_ID：会话键退回它，而不是留空")
    void sessionKeyFallsBackToTheConversationId() {
        AuditEvent.Scope scope = ToolCallScopes.scopeOf(context(Map.of(
                ChatMemory.CONVERSATION_ID, "session-child")));

        assertThat(scope.sessionKey())
                .as("留空的话，按会话查这次工具调用就一条也命不中").isEqualTo("session-child");
        assertThat(scope.sessionId()).isEqualTo("session-child");
        assertThat(scope.agentId())
                .as("读不到就落 unknown：那一格空着的话，多 agent 部署里「这条是谁干的」永远答不了")
                .isEqualTo("unknown");
    }

    @Test
    @DisplayName("没有工具上下文：给一个空作用域，不抛")
    void missingContextIsAnEmptyScope() {
        assertThat(ToolCallScopes.scopeOf(null).executionId()).isNull();
        assertThat(ToolCallScopes.toolCallIdOf(null)).isNull();
    }

    @Test
    @DisplayName("调用编号只在真的有值时才给：空白与缺失都算没有")
    void toolCallIdStaysNullWhenUnknown() {
        assertThat(ToolCallScopes.toolCallIdOf(context(Map.of(ContextKeys.TOOL_CALL_ID, "call-1"))))
                .isEqualTo("call-1");
        assertThat(ToolCallScopes.toolCallIdOf(context(Map.of(ContextKeys.TOOL_CALL_ID, "  "))))
                .as("空白不算一个编号").isNull();
        assertThat(ToolCallScopes.toolCallIdOf(context(Map.of()))).isNull();
    }

    @Test
    @DisplayName("超时最具体：包在取消里也算超时")
    void timeoutWinsOverCancellation() {
        RunOutcome outcome = RunOutcome.of(new IOException("包装层",
                new TimeoutException("等了 30 秒")));

        assertThat(outcome.status()).isEqualTo(AuditStatus.TIMED_OUT);
        assertThat(outcome.errorCode()).isEqualTo(AuditErrorCode.RUN_TIMED_OUT);
    }

    @Test
    @DisplayName("中断与 IO 都按取消记；其余按失败记；没有异常也只能记失败")
    void cancellationAndFailureAreToldApart() {
        assertThat(RunOutcome.of(new InterruptedException("被打断")).status())
                .isEqualTo(AuditStatus.CANCELLED);
        assertThat(RunOutcome.of(new UncheckedIOException(new IOException("断了"))).errorCode())
                .isEqualTo(AuditErrorCode.RUN_CANCELLED);
        assertThat(RunOutcome.of(new IllegalStateException("模型报错")).errorCode())
                .isEqualTo(AuditErrorCode.RUN_FAILED);
        assertThat(RunOutcome.of(null).status())
                .as("没有异常可看时不能因为「不知道」就不记").isEqualTo(AuditStatus.FAILED);
    }

    private static ToolContext context(Map<String, Object> values) {
        return new ToolContext(new HashMap<>(values));
    }
}
