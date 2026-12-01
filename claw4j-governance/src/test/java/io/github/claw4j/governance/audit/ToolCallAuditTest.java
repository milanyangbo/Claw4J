package io.github.claw4j.governance.audit;

import io.github.claw4j.domain.principal.Principal;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 「什么时候该记一条什么事件」这一层规则（ADR-0027 决定二）。
 *
 * <p>它不碰库：{@link ToolCallAudit} 只认 {@link AuditSink} 这个接口，所以这一份测试能看见
 * <b>真正产生的事件</b>，而不是「某个方法被调用了」。这也是接缝存在的理由——把规则与落库分开，
 * 断言一条事件不需要起容器。
 */
class ToolCallAuditTest {

    private final List<AuditEvent> events = new ArrayList<>();

    private final ToolCallAudit audit = new ToolCallAudit(events::add);

    private static AuditEvent.Scope scope() {
        return AuditEvent.Scope.of("exec-1", "session-a", new Principal("zhang"), "http");
    }

    @Test
    @DisplayName("一轮开始与结束各一条，结束那条带状态与错误码")
    void runStartAndFinishAreRecorded() {
        audit.runStarted(scope());
        audit.runFinished(scope(), AuditStatus.SUCCEEDED, null);

        assertThat(events).hasSize(2);
        assertThat(events.getFirst().action()).isEqualTo(AuditAction.AGENT_RUN_STARTED);
        assertThat(events.get(1).action()).isEqualTo(AuditAction.AGENT_RUN_FINISHED);
        assertThat(events.get(1).status()).isEqualTo(AuditStatus.SUCCEEDED);
        assertThat(events.get(1).errorCode()).isNull();
    }

    @Test
    @DisplayName("失败的一轮：状态是 failed，错误码落归一化值而不是异常类型名")
    void failedRunCarriesTheNormalisedCode() {
        audit.runFinished(scope(), AuditStatus.FAILED, AuditErrorCode.TOOL_FAILED);

        assertThat(events).singleElement().satisfies(event -> {
            assertThat(event.status()).isEqualTo(AuditStatus.FAILED);
            assertThat(event.errorCode()).isEqualTo(AuditErrorCode.TOOL_FAILED);
        });
    }

    @Test
    @DisplayName("工具名空白时一条都不写：没有名字的事件谁都对不上")
    void namelessToolEventsAreDropped() {
        audit.toolStarted(scope(), "  ", "{}", "call-1");
        audit.toolFinished(scope(), null, "{}", null, "call-1");
        audit.rejected(scope(), "", "{}", "call-1");

        assertThat(events).isEmpty();
    }

    @Test
    @DisplayName("工具正常返回记 succeeded，抛异常记 failed + tool_failed")
    void toolOutcomeDecidesStatusAndCode() {
        audit.toolStarted(scope(), "querySales", "{\"sql\":\"select 1\"}", "call-1");
        audit.toolFinished(scope(), "querySales", "{\"sql\":\"select 1\"}", null, "call-1");
        audit.toolFinished(scope(), "querySales", "{\"sql\":\"select 1\"}",
                "IllegalStateException", "call-2");

        assertThat(events).hasSize(3);
        assertThat(events.get(1).status()).isEqualTo(AuditStatus.SUCCEEDED);
        assertThat(events.get(1).errorCode()).isNull();
        assertThat(events.get(2).status()).isEqualTo(AuditStatus.FAILED);
        assertThat(events.get(2).errorCode()).isEqualTo(AuditErrorCode.TOOL_FAILED);
    }

    @Test
    @DisplayName("被拦下只写一条 finished/blocked：动作没开始，就没有开始那一条")
    void rejectedWritesOnlyTheFinishEvent() {
        audit.rejected(scope(), "Bash", "{\"command\":\"rm -rf /\"}", "call-9");

        assertThat(events).singleElement().satisfies(event -> {
            assertThat(event.action()).isEqualTo(AuditAction.TOOL_ACTION_FINISHED);
            assertThat(event.status()).isEqualTo(AuditStatus.BLOCKED);
            assertThat(event.errorCode()).isEqualTo(AuditErrorCode.TOOL_BLOCKED);
            assertThat(event.approvalId()).as("被拦下时没有批准过任何一条").isNull();
            assertThat(event.argsDigest())
                    .as("参数原文不进库，只留指纹，且与审批那条用同一个函数")
                    .isEqualTo(ToolCallAudit.digest("Bash", "{\"command\":\"rm -rf /\"}").orElseThrow());
            assertThat(event.toolCallId())
                    .as("调用编号也是哈希后落库的，原文不写进去").startsWith("sha256:");
        });
    }

    @Test
    @DisplayName("同一份参数换键序是同一个动作；参数还没收全时留空，不编半截指纹")
    void digestIgnoresKeyOrderAndStaysEmptyWhenUnknown() {
        String a = ToolCallAudit.digest("querySales", "{\"sql\":\"select 1\",\"limit\":10}").orElseThrow();
        String b = ToolCallAudit.digest("querySales", "{\"limit\":10,\"sql\":\"select 1\"}").orElseThrow();

        assertThat(a)
                .as("同一份参数换个键序就是同一个动作，指纹必须一样，否则「同一次批准」对不上")
                .isEqualTo(b);
        assertThat(ToolCallAudit.digest("other", "{\"sql\":\"select 1\",\"limit\":10}").orElseThrow())
                .as("换个工具名就该是另一份指纹").isNotEqualTo(a);
        assertThat(ToolCallAudit.digest("querySales", "  "))
                .as("空参数归一成 {}，不因为「没写参数」就换个指纹").isEqualTo(
                        ToolCallAudit.digest("querySales", "{}"));
        assertThat(ToolCallAudit.digest("querySales", "not-json"))
                .as("不是完整的 JSON（流式时参数还在路上）就留空").isEmpty();
        assertThat(ToolCallAudit.digest(null, "{}")).isEmpty();
    }

    @Test
    @DisplayName("兑现的批准记到交接表里；没有交接表时什么也不做")
    void grantedGoesThroughDecisionFacts() {
        Map<String, String> facts = new HashMap<>();
        ToolCallAudit withFacts = new ToolCallAudit(events::add, new DecisionFacts() {
            @Override
            public void grant(String executionId, String toolName, String argsDigest, String approvalId) {
                facts.put(executionId + "|" + toolName + "|" + argsDigest, approvalId);
            }

            @Override
            public String take(String executionId, String toolName, String argsDigest) {
                return facts.remove(executionId + "|" + toolName + "|" + argsDigest);
            }

            @Override
            public int prune(java.time.Duration age) {
                return 0;
            }
        });

        withFacts.granted("exec-1", "Bash", "digest-1", "ap-1");
        assertThat(facts).containsValue("ap-1");

        audit.granted("exec-1", "Bash", "digest-1", "ap-2");
        assertThat(facts).as("没配交接表时不该凭空造一个").containsOnlyKeys("exec-1|Bash|digest-1");
    }

    @Test
    @DisplayName("账本抛异常或为空都不影响调用方：记账不是回答的前置条件")
    void ledgerFailuresAreSwallowed() {
        new ToolCallAudit(null).runStarted(scope());

        ToolCallAudit broken = new ToolCallAudit(event -> {
            throw new IllegalStateException("库连不上");
        });
        broken.runStarted(scope());
        broken.rejected(scope(), "Bash", "{}", null);

        assertThat(broken).isNotNull();
    }
}
