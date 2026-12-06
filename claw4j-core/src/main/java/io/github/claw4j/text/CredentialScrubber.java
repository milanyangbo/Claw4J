package io.github.claw4j.text;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 工具结果里的凭证类内容：抹成 {@code ***}（ADR-0075 裁决二）。
 *
 * <p>只针对"对后续推理没有价值"的那一类——令牌、私钥、密码、带凭据的 URL。业务数据（金额、客户名、
 * 台账行、文件正文）一律不动：模型要靠它们接着做事，打掉了等于砍掉多步能力。
 *
 * <p>落点在 {@code UntrustedToolCallback.Sanitizing}，所以三个出口同时干净：模型看不到、会话库看不到、
 * {@code raw} 档的 SSE 事件也看不到。
 *
 * <p>为什么在工具出口而不是写库前：框架的会话日志只有一个副本，写库前改内容会让
 * {@code PromptHistory} 的内容比对认不出重叠，整段历史被重复拼进提示词。详见 ADR-0075。
 */
public final class CredentialScrubber {

    /** 掩码后的样子：整段替掉，不保留首尾——凭证的长度本身也是信息。 */
    static final String MASK = "***";

    /**
     * {@code Authorization: Bearer xxx} 与裸 {@code Bearer xxx}；头名保留，值抹掉。
     *
     * <p>认证方案那一段（{@code Basic} / {@code Digest} / {@code Bearer}）一起吃进去：
     * 只吃 {@code Bearer} 的话，{@code Authorization: Basic dXNlcjpwYXNz} 会把口令留在原地。
     */
    private static final Pattern AUTHORIZATION = Pattern.compile(
            "(?i)(authorization\\s*[:=]\\s*)(?:[a-z][a-z0-9-]*\\s+)?([^\\s\"',;}\\]]+)");

    /** PEM 私钥块：保留首尾行，中间抹掉。 */
    private static final Pattern PEM_PRIVATE_KEY = Pattern.compile(
            "-----BEGIN ([A-Z ]*PRIVATE KEY)-----[\\s\\S]*?-----END \\1-----");

    /** 常见厂商的密钥前缀。认得住的就这几家，其余的交给下面的字段名那一类。 */
    private static final Pattern VENDOR_KEY = Pattern.compile(
            "(?<![A-Za-z0-9])(sk-[A-Za-z0-9_-]{8,}|sk-ant-[A-Za-z0-9_-]{8,}"
                    + "|ghp_[A-Za-z0-9]{16,}|github_pat_[A-Za-z0-9_]{16,}"
                    + "|AKIA[0-9A-Z]{16}|AIza[0-9A-Za-z_-]{20,})");

    /** 字段名那一类：{@code password=…}、{@code "api_key": "…"}。只认明确的几个名字。 */
    private static final Pattern SECRET_FIELD = Pattern.compile(
            "(?i)(\"?(?:password|passwd|pwd|secret|client[_-]?secret|api[_-]?key|access[_-]?key"
                    + "|private[_-]?key)\"?\\s*[:=]\\s*)(\"?)([^\\s\"',;}\\]]+)\\2");

    /** 带凭据的 URL：{@code scheme://user:pass@host}。用户名保留，密码抹掉。 */
    private static final Pattern CREDENTIAL_URL = Pattern.compile("(://[^/\\s:@]+):([^/\\s@]+)@");

    private CredentialScrubber() {
    }

    /**
     * 抹掉文本里的凭证类内容，其余原样返回。
     *
     * @param text 工具结果的原文，可为 null
     * @return 抹过的文本；输入为 null 或空时原样返回
     */
    public static String scrub(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String scrubbed = AUTHORIZATION.matcher(text)
                .replaceAll(m -> m.group(1) + MASK);
        scrubbed = PEM_PRIVATE_KEY.matcher(scrubbed)
                .replaceAll(m -> "-----BEGIN " + m.group(1) + "-----" + MASK + "-----END " + m.group(1) + "-----");
        scrubbed = VENDOR_KEY.matcher(scrubbed).replaceAll(MASK);
        scrubbed = SECRET_FIELD.matcher(scrubbed)
                .replaceAll(m -> m.group(1) + m.group(2) + MASK + m.group(2));
        return CREDENTIAL_URL.matcher(scrubbed).replaceAll(m -> m.group(1) + ":" + MASK + "@");
    }

    /**
     * 数一数有多少处该抹——只用于日志与指标，不参与判定。
     *
     * @param text 待检查的文本，可为 null
     * @return 命中处数
     */
    public static int countHits(String text) {
        if (text == null || text.isEmpty()) {
            return 0;
        }
        return count(AUTHORIZATION, text) + count(PEM_PRIVATE_KEY, text) + count(VENDOR_KEY, text)
                + count(SECRET_FIELD, text) + count(CREDENTIAL_URL, text);
    }

    private static int count(Pattern pattern, String text) {
        Matcher matcher = pattern.matcher(text);
        int count = 0;
        while (matcher.find()) {
            count++;
        }
        return count;
    }
}
