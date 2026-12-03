package io.github.claw4j.governance.approval;

import io.github.claw4j.domain.principal.Elevation;
import io.github.claw4j.domain.principal.Principal;
import io.github.claw4j.governance.audit.AuditEvent;
import io.github.claw4j.governance.audit.AuditSink;

import java.time.Instant;
import java.util.Objects;
import java.util.UUID;

/**
 * 把一次提权切换变成账本里的一行（ADR-0068 裁决二）。
 *
 * <p>落库形状：{@code kind=elevated}、{@code action=elevated.changed}、{@code status=succeeded}，
 * 会话键与发起人照常填，变更写进 {@code detail}（{@code off->full until 2026-12-03T05:10:00Z}）。
 *
 * <p><b>执行编号是自己生成的</b>（{@code elevated:<uuid>}）：{@code /elevated} 天然不在任何一次运行里，
 * 而账本见到没有执行编号的行会直接跳过。不生成的话，症状是"切换成功、审计里没有"。
 *
 * <p>不填 {@code channel}：那一列有约束只允许消息行使用。要追"从哪个通道发的命令"，
 * 得给它加一列，那是另一件事（记在票 05 的缺口里）。
 */
public final class ElevatedAuditSink implements ElevationAudit {

    private final AuditSink ledger;

    /**
     * @param ledger 账本，必填
     */
    public ElevatedAuditSink(AuditSink ledger) {
        this.ledger = Objects.requireNonNull(ledger, "ledger");
    }

    @Override
    public void changed(Principal principal, String conversationKey, Elevation from, Elevation to,
                        Instant until) {
        // 执行编号在这里生成而不是在 AuditEvent 里：那个工厂要保持"scope 说什么就是什么"，
        // 而"提权没有轮次、要自己编一个"是这一层的知识。
        AuditEvent.Scope scope = new AuditEvent.Scope("elevated:" + UUID.randomUUID(), conversationKey,
                null, AuditEvent.Scope.UNKNOWN_AGENT, principal == null ? null : principal.userId(), null);
        ledger.record(AuditEvent.elevatedChanged(scope, from, to, until));
    }
}
