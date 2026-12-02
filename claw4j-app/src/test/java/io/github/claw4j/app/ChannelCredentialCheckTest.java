package io.github.claw4j.app;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 通道凭据半配要在启动时拦住（ADR-0066 票 02）。
 *
 * <p>半配的部署以前整块不装配、启动日志里一句话都没有：进程在跑、端口在听，机器人根本没连。
 */
class ChannelCredentialCheckTest {

    @Test
    @DisplayName("半配（只给 app-id）→ 抛，且点名配置项与缺的那一样")
    void halfConfiguredChannelRefusesToStart() {
        assertThatThrownBy(() -> ChannelCredentialCheck.verify(Map.of("feishu", List.of("app-secret"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("claw4j.channel.feishu")
                .hasMessageContaining("app-secret");
    }

    @Test
    @DisplayName("凭据全空 → 不抛（那是「这个通道没开」，本地默认）")
    void emptyCredentialsMeanTheChannelIsOff() {
        assertThatCode(() -> ChannelCredentialCheck.verify(Map.of()))
                .as("判据要是「缺凭据就失败」，本地开发一次都起不来")
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("两条通道都半配时，两条都要被点名")
    void namesEveryHalfConfiguredChannel() {
        assertThatThrownBy(() -> ChannelCredentialCheck.verify(Map.of(
                "feishu", List.of("app-secret"),
                "wecom", List.of("corp-secret", "agent-id"))))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("claw4j.channel.feishu")
                .hasMessageContaining("claw4j.channel.wecom")
                .hasMessageContaining("corp-secret")
                .hasMessageContaining("agent-id");
    }
}
