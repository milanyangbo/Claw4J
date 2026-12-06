package io.github.claw4j.text;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 工具出口的凭证抹除（ADR-0075 裁决二）。
 *
 * <p>两类判据要同时成立：凭证一定没了；业务数据一定还在。第二条不是"顺带检查"——它才是这个类存在的
 * 理由：掩码过头等于把多步任务的依据砍掉。
 */
class CredentialScrubberTest {

    @Test
    @DisplayName("Authorization 头只留头名，值整段抹掉（带不带 Bearer 都算）")
    void masksAuthorizationAndKeepsBusinessNumbers() {
        String text = """
                台账最后一行 2026-10，差异 860.00
                Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.payload.sig
                authorization=Basic dXNlcjpwYXNz
                """;

        String scrubbed = CredentialScrubber.scrub(text);

        assertThat(scrubbed)
                .as("值不许留下任何片段")
                .doesNotContain("eyJhbGciOiJIUzI1NiJ9")
                .doesNotContain("dXNlcjpwYXNz")
                .contains("Authorization: ***")
                .contains("authorization=***");
        assertThat(scrubbed)
                .as("业务数据不动")
                .contains("2026-10")
                .contains("860.00");
    }

    @Test
    @DisplayName("私钥块整段抹掉，首尾行留着让人看出这里原本有一把私钥")
    void masksPemBlocks() {
        String text = """
                -----BEGIN RSA PRIVATE KEY-----
                MIIEowIBAAKCAQEAx7Vb
                b3RoZXIgbGluZQ==
                -----END RSA PRIVATE KEY-----
                后面还有一句业务说明
                """;

        String scrubbed = CredentialScrubber.scrub(text);

        assertThat(scrubbed)
                .doesNotContain("MIIEowIBAAKCAQEAx7Vb")
                .contains("-----BEGIN RSA PRIVATE KEY-----***-----END RSA PRIVATE KEY-----")
                .contains("后面还有一句业务说明");
    }

    @Test
    @DisplayName("厂商密钥前缀与 password / api_key 这类字段名一起认")
    void masksVendorKeysAndSecretFields() {
        String text = """
                OPENAI_API_KEY=sk-proj-abcdefgh12345678
                {"password":"hunter2","api_key":"abcdef123456"}
                AKIAIOSFODNN7EXAMPLE
                """;

        String scrubbed = CredentialScrubber.scrub(text);

        assertThat(scrubbed)
                .doesNotContain("sk-proj-abcdefgh12345678")
                .doesNotContain("hunter2")
                .doesNotContain("abcdef123456")
                .doesNotContain("AKIAIOSFODNN7EXAMPLE");
        assertThat(scrubbed).contains("OPENAI_API_KEY=***");
    }

    @Test
    @DisplayName("带凭据的 URL 只抹密码，用户名留着——不然看不出这是谁的连接串")
    void masksCredentialInUrl() {
        String scrubbed = CredentialScrubber.scrub("jdbc:postgresql://app:supersecret@db:5432/sales");

        assertThat(scrubbed)
                .isEqualTo("jdbc:postgresql://app:***@db:5432/sales");
    }

    @Test
    @DisplayName("没凭证的文本逐字返回：不许做任何别的改写")
    void leavesOrdinaryTextAlone() {
        String text = "第 3 行：客户 A 退款 2 笔，合计 860.00 元；联系电话 138****5678";

        assertThat(CredentialScrubber.scrub(text)).isEqualTo(text);
        assertThat(CredentialScrubber.countHits(text)).isZero();
    }

    @Test
    @DisplayName("空与 null 原样返回，不造 NPE")
    void passesThroughEmptyInput() {
        assertThat(CredentialScrubber.scrub(null)).isNull();
        assertThat(CredentialScrubber.scrub("")).isEmpty();
    }
}
