package io.github.claw4j.app;

import io.github.claw4j.agent.session.SessionVisibility;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 可见性 = all 而多人可及要拦住（ADR-0066 票 05）。
 *
 * <p>以前只有一条 INFO。判据取窄：单用户部署照常起，只有「真的能被多个人敲到」才拒绝。
 */
class SessionVisibilityGuardTest {

    @Test
    @DisplayName("两个人 + all → 抛")
    void refusesAllWhenMultiplePeopleAreAdmitted() {
        assertThatThrownBy(() -> SessionVisibilityGuard.verify(SessionVisibility.ALL, Set.of("alice", "bob")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("claw4j.tools.sessions.visibility")
                .hasMessageContaining("alice");
    }

    @Test
    @DisplayName("准入写 * + all → 抛（人数未知，取严）")
    void refusesAllWhenAdmissionIsWildcard() {
        assertThatThrownBy(() -> SessionVisibilityGuard.verify(SessionVisibility.ALL, Set.of("*")))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("claw4j.tools.sessions.visibility");
    }

    @Test
    @DisplayName("一个人 + all → 不抛（单机默认）")
    void allowsAllForASingleUser() {
        assertThatCode(() -> SessionVisibilityGuard.verify(SessionVisibility.ALL, Set.of("alice")))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("一个人都进不来 + all → 不抛（谈不上串话）")
    void allowsAllWhenNobodyCanGetIn() {
        assertThatCode(() -> SessionVisibilityGuard.verify(SessionVisibility.ALL, Set.of()))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("多人 + self → 不抛")
    void allowsSelfForManyUsers() {
        assertThatCode(() -> SessionVisibilityGuard.verify(SessionVisibility.SELF, Set.of("alice", "bob")))
                .doesNotThrowAnyException();
    }
}
