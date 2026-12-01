package io.github.claw4j.governance.audit;

import io.github.claw4j.tool.failure.ToolFailureCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 工具失败的两个词表必须逐字一致（ADR-0058）。
 *
 * <p>为什么要一条用例钉住：{@link ToolFailureCode} 在 core（模型看到的那一侧），
 * {@link AuditErrorCode} 在 governance（落库那一侧），两份枚举是分层的代价。
 * 一旦有人只改一边，表现是"审计里是 tool_timed_out、模型看到 tool_timeout"——
 * 两边都自洽，合起来对不上，而且不报错。
 */
@DisplayName("工具失败词表：core 与审计逐字一致")
class ToolFailureVocabularyTest {

    @Test
    @DisplayName("四个码两两相同")
    void codesMatchTheAuditVocabulary() {
        assertThat(ToolFailureCode.TIMED_OUT.code()).isEqualTo(AuditErrorCode.TOOL_TIMED_OUT.column());
        assertThat(ToolFailureCode.CANCELLED.code()).isEqualTo(AuditErrorCode.TOOL_CANCELLED.column());
        assertThat(ToolFailureCode.BLOCKED.code()).isEqualTo(AuditErrorCode.TOOL_BLOCKED.column());
        assertThat(ToolFailureCode.FAILED.code()).isEqualTo(AuditErrorCode.TOOL_FAILED.column());
    }

    @Test
    @DisplayName("只有超时与取消允许重试：被拦与未知失败不给这个建议")
    void onlyTransientFailuresAreRetryable() {
        assertThat(ToolFailureCode.TIMED_OUT.retryable()).isTrue();
        assertThat(ToolFailureCode.CANCELLED.retryable()).isTrue();
        assertThat(ToolFailureCode.BLOCKED.retryable()).isFalse();
        assertThat(ToolFailureCode.FAILED.retryable()).isFalse();
    }
}
