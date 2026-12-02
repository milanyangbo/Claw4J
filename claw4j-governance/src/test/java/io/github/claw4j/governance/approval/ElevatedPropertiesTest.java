package io.github.claw4j.governance.approval;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 提权名单里的 {@code *} 是显式通配（ADR-0067 票 09）。
 *
 * <p>改之前 {@code contains(userId)} 是精确匹配：写 {@code ["*"]} 只会允许一个名字真叫 {@code *}
 * 的用户，于是「默认谁都能提权」这句话是假的。语义与 {@code claw4j.channel.*.users} 的 {@code *}
 * 对齐——那里已经写明「显式写下的谁都行」。
 */
class ElevatedPropertiesTest {

    @Test
    @DisplayName("名单里写 * → 任何人都能过")
    void wildcardAllowsAnyUser() {
        assertThat(properties(List.of("*")).allows("alice"))
                .as("精确匹配的话，这一条在默认部署里永远为假")
                .isTrue();
        assertThat(properties(List.of("*")).allows("ou_1234abcd")).isTrue();
    }

    @Test
    @DisplayName("写具体名字时只放行那个人")
    void exactNameStillAllowsOnlyThatUser() {
        ElevatedProperties properties = properties(List.of("alice"));

        assertThat(properties.allows("alice")).isTrue();
        assertThat(properties.allows("bob")).isFalse();
    }

    @Test
    @DisplayName("名单为空仍然是谁都不许，不是人人能提权")
    void emptyRosterAllowsNobody() {
        assertThat(properties(List.of()).allows("alice"))
                .as("空 = 没配，方向只能是「不许」")
                .isFalse();
    }

    @Test
    @DisplayName("关掉开关时，* 也不生效")
    void disabledIgnoresWildcard() {
        ElevatedProperties properties = new ElevatedProperties(false, List.of("*"), Duration.ofMinutes(30));

        assertThat(properties.allows("alice")).isFalse();
    }

    private static ElevatedProperties properties(List<String> allowFrom) {
        return new ElevatedProperties(true, allowFrom, Duration.ofMinutes(30));
    }
}
