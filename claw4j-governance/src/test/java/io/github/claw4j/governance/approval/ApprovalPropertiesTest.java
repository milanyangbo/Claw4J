package io.github.claw4j.governance.approval;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 审批的两条策略要在启动时自洽（ADR-0066 票 01）。
 *
 * <p>「有人要用审批、而没人能批」这种部署以前能起来，然后每个标了审批的工具都 100% 用不了：
 * 请求挂到 ttl 过期，再按「没批」拒。判据取窄——默认部署（没人要用审批）照常起。
 */
class ApprovalPropertiesTest {

    @Test
    @DisplayName("有工具要审批而没人能批：抛，且点名两个键")
    void refusesWhenToolsRequireApprovalButNobodyCanApprove() {
        ApprovalProperties properties = new ApprovalProperties();
        properties.setRequiredTools(List.of("querySales"));

        assertThatThrownBy(properties::validate)
                .as("这种部署里每个被标审批的工具都会挂到过期然后被拒")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("claw4j.approval.required-tools")
                .hasMessageContaining("claw4j.approval.approvers")
                .hasMessageContaining("querySales");
    }

    @Test
    @DisplayName("没人要用审批、审批人也空：不抛（默认部署照常起）")
    void staysQuietWhenNothingNeedsApproval() {
        assertThatCode(new ApprovalProperties()::validate)
                .as("判据要是「审批人为空就失败」，默认部署就全起不来了")
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("有工具要审批、审批人也填了：不抛")
    void allowsWhenBothSidesAreFilled() {
        ApprovalProperties properties = new ApprovalProperties();
        properties.setRequiredTools(List.of("querySales"));
        properties.setApprovers(List.of("alice"));

        assertThatCode(properties::validate).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("留存默认值与审计同一口径：30 天、10 万行")
    void retentionDefaultsMatchTheAuditLedger() {
        ApprovalProperties defaults = new ApprovalProperties();

        assertThat(defaults.getRetention())
                .as("这张表以前只进不出；审计是 30 天，审批行没有理由留得更久")
                .isEqualTo(Duration.ofDays(30));
        assertThat(defaults.getMaxRows()).isEqualTo(100_000);
    }

    @Test
    @DisplayName("留存配成 0 或负：拒绝启动，不是「永远不清」")
    void refusesNonPositiveRetention() {
        ApprovalProperties forever = new ApprovalProperties();
        forever.setRetention(Duration.ZERO);

        assertThatThrownBy(forever::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("claw4j.approval.retention");

        ApprovalProperties noRows = new ApprovalProperties();
        noRows.setMaxRows(0);

        assertThatThrownBy(noRows::validate)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("claw4j.approval.max-rows");
    }
}
