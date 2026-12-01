package io.github.claw4j.governance.approval;

/**
 * 审批链上「给人看的那一行」的清洗（票 07）。
 *
 * <p><b>为什么需要</b>：审批的对象是<b>那一条具体调用</b>，所以审批人看到的那一行必须逐字符
 * 等于将要执行的那一行——执行侧已经在拿 {@code frozen_plan} 逐字符比，展示侧不能留一个
 * 「看不见的字符」。方向控制符（{@code U+202A}–{@code U+202E}、{@code U+2066}–{@code U+2069}）
 * 能让屏幕上显示的顺序和真实字节的顺序不一致，零宽字符（{@code U+200B}–{@code U+200F}、
 * {@code U+FEFF}）在卡片上根本看不见。人看着 A 点下同意，跑的是 B。
 *
 * <p><b>只处理"看不见"，不处理"长得像"</b>：同形字（西里尔 {@code а} 冒充拉丁 {@code a}）
 * 不归这里管。归一了之后「这个工具到底叫什么」会对不上工具名，那是另一个问题。
 *
 * <p><b>换行与制表折成单个空格</b>：卡片与消息都是一行一条，让参数里的换行原样带出去，
 * 等于让模型决定这张卡片有几行。
 */
final class Visible {

    private Visible() {
    }

    /**
     * 剥掉不可见字符，把换行/制表/连续空白压成一个空格，并去掉首尾空白。
     *
     * @param raw 原始文本，可为 {@code null}
     * @return 清洗后的文本；{@code null} 原样返回
     */
    static String of(String raw) {
        if (raw == null || raw.isEmpty()) {
            return raw;
        }
        StringBuilder out = new StringBuilder(raw.length());
        boolean pendingSpace = false;
        for (int i = 0; i < raw.length(); ) {
            int codePoint = raw.codePointAt(i);
            i += Character.charCount(codePoint);
            if (codePoint == ' ' || codePoint == '\n' || codePoint == '\r' || codePoint == '\t') {
                // 前导空白直接丢（等价 strip），中间与尾部留到"后面确实还有字"时再补一个。
                pendingSpace = out.length() > 0;
                continue;
            }
            if (hidden(codePoint)) {
                continue;
            }
            if (pendingSpace) {
                out.append(' ');
                pendingSpace = false;
            }
            out.appendCodePoint(codePoint);
        }
        return out.toString();
    }

    /**
     * 这个码位是不是"看不见"的。
     *
     * <p>按 Unicode 类别判而不是列字符表：类别是标准给的，字符表会漏。{@code CONTROL} 里
     * 我们真正想要的（{@code \n \r \t}）已经在前一步折掉了，剩下的都是不该出现的。
     *
     * @param codePoint 码位
     * @return 看不见时为 true
     */
    private static boolean hidden(int codePoint) {
        return switch (Character.getType(codePoint)) {
            case Character.CONTROL, Character.FORMAT, Character.SURROGATE,
                 Character.PRIVATE_USE, Character.UNASSIGNED -> true;
            default -> false;
        };
    }
}
