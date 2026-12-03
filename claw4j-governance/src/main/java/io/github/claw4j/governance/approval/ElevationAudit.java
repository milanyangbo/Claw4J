package io.github.claw4j.governance.approval;

import io.github.claw4j.domain.principal.Elevation;
import io.github.claw4j.domain.principal.Principal;

import java.time.Instant;

/**
 * 提权档变了的落点（ADR-0068 裁决二）。
 *
 * <p>为什么是接口而不是直接依赖账本：{@code /elevated} 在 agent 模块里处理，而账本要数据库。
 * 分开之后，切换这条规则可以在没有库的地方验——传一个记进 List 的 lambda 就够。
 *
 * <p>只记<b>成功切换</b>。被拒（不在名单、部署没开）不记：那是别人的探测，不该污染账本；
 * 要记就单独开一个 {@code elevated.denied}，那是另一件事。
 */
@FunctionalInterface
public interface ElevationAudit {

    /**
     * 一次切换落定了。
     *
     * @param principal 发起人，可为 null（取不到身份也要记，见 {@code AuditEvent.Scope}）
     * @param conversationKey 这一段对话的键；提权的作用域就是它
     * @param from 改之前的档
     * @param to 改之后的档
     * @param until 到什么时候自动失效；为 null 表示没设到期
     */
    void changed(Principal principal, String conversationKey, Elevation from, Elevation to, Instant until);

    /** 没接审计时用这一份：什么都不做，也不假装记了。 */
    ElevationAudit NONE = (principal, conversationKey, from, to, until) -> {
    };
}
