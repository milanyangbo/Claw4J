package io.github.claw4j.rag.citation;

import io.github.claw4j.rag.store.RagMetadata;
import org.springframework.ai.document.Document;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 回答里的出处编号：怎么认、怎么判、缺了怎么补（ADR-0062）。
 *
 * <p>为什么需要一个独立的值类型：判定只有一句"引用是否落在注入范围内"，但三处都要用到它——
 * 出站校验、指标标签、兜底清单。三处各写一遍正则，迟早在某处把 {@code [1]} 认成 {@code 1]}，
 * 而认错的表现是"合规率虚高"，没人会去查。
 *
 * <p>编号口径与提示词完全一致：注入格式是 {@code [n] 路径 第 N 段}，{@code n} 从 1 起，
 * 所以"越界"就是 {@code n > 注入条数}——那种引用比不标更坏，它指向一段不存在的原文。
 */
public final class Citation {

    /** 兜底清单最多列这么多条，多的写「…等 N 段」：全列出来会把回答淹掉。 */
    static final int MAX_LISTED = 5;

    /** 只认一行的 {@code [n]}。三位数够用：单轮注入的段落数远小于这个量级。 */
    private static final Pattern MARK = Pattern.compile("\\[(\\d{1,3})]");

    /**
     * 判定结果。标签值进指标，顺序不要改（改了下游看板的历史曲线就对不上）。
     */
    public enum Verdict {

        /** 有编号且都在注入范围内。 */
        OK("ok"),

        /** 一个编号都没有。 */
        MISSING("missing"),

        /** 有编号，但至少一个越界。 */
        OUT_OF_RANGE("out_of_range");

        private final String tag;

        Verdict(String tag) {
            this.tag = tag;
        }

        /** 指标里的标签值。 */
        public String tag() {
            return tag;
        }
    }

    private Citation() {
    }

    /**
     * 判一段回答合不合规。
     *
     * <p>注入 0 段时调用方不该问这个问题（没有可引的东西），这里按 {@code OK} 处理，
     * 免得某个漏判的分支把闲聊也算进"缺出处"。
     *
     * @param answer   模型返回的正文，可空
     * @param injected 这一轮注入提示词的段落数
     * @return 判定
     */
    public static Verdict verdict(String answer, int injected) {
        if (injected <= 0) {
            return Verdict.OK;
        }
        List<Integer> cited = numbers(answer);
        if (cited.isEmpty()) {
            return Verdict.MISSING;
        }
        boolean inRange = cited.stream().allMatch(n -> n >= 1 && n <= injected);
        return inRange ? Verdict.OK : Verdict.OUT_OF_RANGE;
    }

    /**
     * 回答里出现过的编号，去重后按升序。
     *
     * @param answer 正文，可空
     * @return 编号；没有时是空列表
     */
    public static List<Integer> numbers(String answer) {
        if (answer == null || answer.isEmpty()) {
            return List.of();
        }
        List<Integer> numbers = new ArrayList<>();
        Matcher matcher = MARK.matcher(answer);
        while (matcher.find()) {
            int number = Integer.parseInt(matcher.group(1));
            if (!numbers.contains(number)) {
                numbers.add(number);
            }
        }
        numbers.sort(Integer::compareTo);
        return numbers;
    }

    /**
     * 兜底清单：这一轮检索到了哪些段落，按注入时用的编号排。
     *
     * <p>措辞是「资料」而不是「依据」：它只说"检索到这些"，说不出"哪一句出自这里"。
     * 把两者混为一谈，兜底自己就成了另一种编造。
     *
     * @param documents 这一轮注入的段落，顺序与提示词里的编号一致
     * @return 以换行开头的清单；没有段落时是空串
     */
    public static String sources(List<Document> documents) {
        if (documents == null || documents.isEmpty()) {
            return "";
        }
        int listed = Math.min(documents.size(), MAX_LISTED);
        StringBuilder text = new StringBuilder("\n\n资料：");
        for (int i = 0; i < listed; i++) {
            text.append("\n[").append(i + 1).append("] ");
            String citation = RagMetadata.citation(documents.get(i));
            text.append(citation.isBlank() ? "未标注来源" : citation);
        }
        if (documents.size() > listed) {
            text.append("\n…等 ").append(documents.size()).append(" 段");
        }
        return text.toString();
    }
}
