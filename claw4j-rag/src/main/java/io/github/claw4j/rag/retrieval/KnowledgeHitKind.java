package io.github.claw4j.rag.retrieval;

import org.springframework.ai.document.Document;

import java.util.List;

/**
 * 这一轮检索到了什么程度（ADR-0058 票 01）。
 *
 * <p>为什么需要它：注入模板原来只有一条「资料相关就用、无关就忽略」，它分不清
 * <b>「这一段确实没写」</b>与<b>「检索没命中」</b>——后者发生时模型接着用训练记忆答，
 * 而且被要求不提"没查到"。三档把这件事分开说，模型才有依据决定要不要说"无法核实"。
 *
 * <p>为什么低分档默认不生效（{@code lowScoreFloor} 配了才算）：它判的那个分数，量纲跟着重排
 * 开关走——重排开着时是重排模型给的相关度（ADR-0060 起才真的写回 {@code score}），关掉时是
 * 「向量 × 0.7 + 全文 × 0.3」的加权分。给它一个默认阈值，等于在一个不知道刻度的尺子上画刻度。
 */
public enum KnowledgeHitKind {

    /** 召回到了，且（配了低分档时）最高分过线。 */
    HIT,

    /** 召回到了，但最高分低于 {@code low-score-floor}：能用，但断言要留余地。 */
    LOW_SCORE,

    /** 一段都没召回：可能是库里没有，也可能是被 {@code min-similarity} 挡光了。 */
    NONE;

    /**
     * 判这一轮的档位。
     *
     * @param documents     最终注入的段落，可空
     * @param lowScoreFloor 低分线；{@code null} 表示不判低分档
     * @return 档位
     */
    public static KnowledgeHitKind of(List<Document> documents, Double lowScoreFloor) {
        if (documents == null || documents.isEmpty()) {
            return NONE;
        }
        if (lowScoreFloor == null) {
            return HIT;
        }
        Double top = topScore(documents);
        if (top == null) {
            // 这一路没给分（重排关掉、全文引擎不写分，都可能）：不判低分。
            // 把"没有分数"读成"分数为零"，会让低分档在半个部署上恒成立——比不判更坏。
            return HIT;
        }
        return top < lowScoreFloor ? LOW_SCORE : HIT;
    }

    /**
     * 最高分。
     *
     * <p>取最大值而不是第一条：重排之后的第一条确实最高，但融合、截断任一步换了顺序，
     * 「第一条」就不再等于「最高分」——那时低分档会漏判。
     *
     * @param documents 注入的段落
     * @return 最高分；一个分数都没有时为 {@code null}
     */
    private static Double topScore(List<Document> documents) {
        Double top = null;
        for (Document document : documents) {
            Double score = document == null ? null : document.getScore();
            if (score != null && (top == null || score > top)) {
                top = score;
            }
        }
        return top;
    }
}
