package io.github.claw4j.tool.failure;

import io.github.claw4j.exec.ApprovalPendingStop;
import io.github.claw4j.exec.ExecViolationException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.definition.DefaultToolDefinition;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.execution.ToolExecutionException;

import java.io.IOException;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 工具失败怎么翻译成给模型的那三个字段（ADR-0058 票 02）。
 *
 * <p>两个层次放在一份里：{@link ToolFailure} 拿异常出码，{@link ExplicitToolFailureProcessor}
 * 是框架真正调用的那个口。它们之间没有别的逻辑，拆成两份文件只会让"改了一边忘了另一边"
 * 更容易发生。
 *
 * <p>这一层不碰库：输入一个异常，输出一个码。判错了不会崩，只会让模型按错的方式处理——
 * "被拦"被读成"超时"，它就会原样重试三次，而这三次都会撞同一堵墙。
 */
@DisplayName("工具失败：种类、能不能再试、回给模型的那段话")
class ToolFailureTest {

    private static final ToolDefinition DEFINITION = DefaultToolDefinition.builder()
            .name("Bash")
            .description("跑一条命令")
            .inputSchema("{\"type\":\"object\"}")
            .build();

    private final ExplicitToolFailureProcessor processor = new ExplicitToolFailureProcessor();

    @Test
    @DisplayName("超时：tool_timed_out，建议再试")
    void timeoutIsRetryable() {
        ToolFailure failure = ToolFailure.of(new TimeoutException("等太久了"));

        assertThat(failure.code()).isEqualTo(ToolFailureCode.TIMED_OUT);
        assertThat(failure.code().code()).isEqualTo("tool_timed_out");
        assertThat(failure.retryable()).isTrue();
        assertThat(failure.toModelText()).contains("\"retryable\":true");
    }

    @Test
    @DisplayName("超时包在 IO 里也算超时，不算取消")
    void nestedTimeoutWinsOverIo() {
        ToolFailure failure = ToolFailure.of(new IOException("下游断了", new TimeoutException("5 秒没回")));

        assertThat(failure.code())
                .as("在 IO 里读成「取消」会让模型以为这条命令本身有问题，其实只是慢")
                .isEqualTo(ToolFailureCode.TIMED_OUT);
    }

    @Test
    @DisplayName("被打断或取消：tool_cancelled，可以再试")
    void cancellationIsRetryable() {
        assertThat(ToolFailure.of(new InterruptedException("被打断")).code())
                .isEqualTo(ToolFailureCode.CANCELLED);
        assertThat(ToolFailure.of(new CancellationException("上游取消")).code())
                .isEqualTo(ToolFailureCode.CANCELLED);
        assertThat(ToolFailure.of(new CancellationException("上游取消")).retryable()).isTrue();
    }

    @Test
    @DisplayName("被策略拦下：tool_blocked，且明确告诉模型别原样重试")
    void blockedIsNotRetryable() {
        ToolFailure failure = ToolFailure.of(new ExecViolationException("这条命令不在白名单里"));

        assertThat(failure.code()).isEqualTo(ToolFailureCode.BLOCKED);
        assertThat(failure.retryable()).isFalse();
        assertThat(failure.toModelText()).contains("原样重试不会通过");
    }

    @Test
    @DisplayName("其余失败：tool_failed，默认不给可重试")
    void unknownFallsBackToFailed() {
        ToolFailure failure = ToolFailure.of(new IllegalArgumentException("参数缺一个必填项"));

        assertThat(failure.code()).isEqualTo(ToolFailureCode.FAILED);
        assertThat(failure.retryable())
                .as("猜错方向比不试更贵：不确定时不鼓励它自己重试")
                .isFalse();
    }

    @Test
    @DisplayName("没有异常信息也不许空着：按未知失败记")
    void nullFailureIsStillAFailure() {
        assertThat(ToolFailure.of(null).code()).isEqualTo(ToolFailureCode.FAILED);
        assertThat(ToolFailure.of(null).message()).isNotBlank();
    }

    @Test
    @DisplayName("回给模型的文本：先脱敏再截断，引号换行都转义")
    void modelTextIsMaskedAndEscaped() {
        String raw = "调用 13812345678 失败，请求体是 {\"sql\": \"select 1\"}\n第二行";
        String text = ToolFailure.of(new IllegalStateException(raw)).toModelText();

        assertThat(text).doesNotContain("13812345678");
        assertThat(text)
                .as("引号不转义会把 JSON 读坏，模型就会看到半截")
                .contains("\\\"sql\\\"");
        assertThat(text).doesNotContain("\n");
        assertThat(text).startsWith("{\"code\":\"tool_failed\"");
    }

    @Test
    @DisplayName("过长的原因截断到 300 字以内，不把上下文吃掉")
    void longMessagesAreTruncated() {
        String text = ToolFailure.of(new IllegalStateException("x".repeat(2000))).toModelText();

        assertThat(text.length()).isLessThan(400);
        assertThat(text).contains("…");
    }

    @Test
    @DisplayName("处理器：普通异常回 tool_failed，不带可重试")
    void processorCarriesTheCode() {
        String text = processor.process(wrap(new IllegalStateException("参数缺一个必填项")));

        assertThat(text).contains("\"code\":\"tool_failed\"").contains("\"retryable\":false");
    }

    @Test
    @DisplayName("处理器：超时走 tool_timed_out，带可重试")
    void processorCarriesTimeout() {
        String text = processor.process(wrap(new IOException("网络抖动", new TimeoutException("5 秒没回"))));

        assertThat(text).contains("\"code\":\"tool_timed_out\"").contains("\"retryable\":true");
    }

    @Test
    @DisplayName("等审批不是失败：文案原样透传，不再包一层")
    void pendingApprovalIsPassedThrough() {
        ApprovalPendingStop pending = new ApprovalPendingStop("ap-1", "Bash");

        String text = processor.process(wrap(pending));

        assertThat(text)
                .as("审批那一侧写好的文案（编号、去哪点）不能被工具的失败格式盖掉")
                .isEqualTo(pending.getMessage());
        assertThat(text).doesNotContain("tool_failed").doesNotContain("retryable");
    }

    @Test
    @DisplayName("处理器：没有异常对象也不许抛")
    void processorTakesNull() {
        assertThat(processor.process(null)).contains("\"code\":\"tool_failed\"");
    }

    private static ToolExecutionException wrap(Throwable cause) {
        return new ToolExecutionException(DEFINITION, cause);
    }
}
