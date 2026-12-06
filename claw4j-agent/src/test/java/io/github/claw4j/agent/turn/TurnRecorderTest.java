package io.github.claw4j.agent.turn;

import io.github.claw4j.domain.audit.MessageReason;
import io.github.claw4j.domain.principal.Principal;
import io.github.claw4j.governance.audit.AuditAction;
import io.github.claw4j.governance.audit.AuditEvent;
import io.github.claw4j.governance.audit.AuditStatus;
import io.github.claw4j.governance.audit.ToolCallAudit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 收尾那一笔账（票 03）：一轮跑完但什么都没给用户时，要在审计上留下原因。
 *
 * <p>为什么值得单独一条：这种轮次在库里与"答完了"完全同形——`status` 都是 `succeeded`，
 * 正文空白、没有工具行、也没有任何会话事件。人看到的是"指令发出去什么都没回来"，
 * 而系统侧没有一个字段能回答"为什么"。
 */
class TurnRecorderTest {

    private final List<AuditEvent> events = new ArrayList<>();

    private final TurnRecorder recorder = new TurnRecorder(new ToolCallAudit(events::add), null);

    private static AuditEvent.Scope scope() {
        return AuditEvent.Scope.of("exec-3", "session-a", new Principal("zhang"), "http");
    }

    @Test
    @DisplayName("没有正文、也没拿到模型响应：收尾那行写 no_visible_payload")
    void noOutputRunCarriesReasonCode() {
        recorder.closeTurn(scope(), "  ", null, null, false);

        assertThat(events).singleElement().satisfies(event -> {
            assertThat(event.action()).isEqualTo(AuditAction.AGENT_RUN_FINISHED);
            assertThat(event.status()).isEqualTo(AuditStatus.SUCCEEDED);
            assertThat(event.reasonCode()).isEqualTo(MessageReason.NO_VISIBLE_PAYLOAD);
        });
    }

    @Test
    @DisplayName("有正文的一轮不写这个字段：写了这个字段就变成噪声")
    void answeredRunHasNoReasonCode() {
        recorder.closeTurn(scope(), "收到。", null, null, true);

        assertThat(events).singleElement().satisfies(event ->
                assertThat(event.reasonCode()).isNull());
    }

    @Test
    @DisplayName("拿到过模型响应、只是正文空：不归这一类，那是模型说了空话，另说")
    void emptyAnswerWithResponseIsNotFlagged() {
        recorder.closeTurn(scope(), "", null, null, true);

        assertThat(events).singleElement().satisfies(event ->
                assertThat(event.reasonCode()).isNull());
    }
}
