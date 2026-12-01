package io.github.claw4j.rag.retrieval;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 「这一轮检索到什么程度」的判定（ADR-0058 票 01）。
 *
 * <p>它不碰库、不碰模型：输入是最终注入的段落，输出是档位。三档里只有 {@link KnowledgeHitKind#NONE}
 * 是默认生效的——低分档要配了线才判，理由写在 {@link KnowledgeHitKind} 的类注释里。
 */
@DisplayName("检索命中分档：命中 / 低分 / 零命中")
class KnowledgeHitKindTest {

    @Test
    @DisplayName("一段都没有：NONE")
    void noneWhenNoDocuments() {
        assertThat(KnowledgeHitKind.of(List.of(), 0.6)).isEqualTo(KnowledgeHitKind.NONE);
        assertThat(KnowledgeHitKind.of(null, 0.6)).isEqualTo(KnowledgeHitKind.NONE);
    }

    @Test
    @DisplayName("没配低分线：有命中一律 HIT，不凭空判低分")
    void hitWhenNoFloorConfigured() {
        assertThat(KnowledgeHitKind.of(List.of(doc(0.51)), null)).isEqualTo(KnowledgeHitKind.HIT);
    }

    @Test
    @DisplayName("最高分过线：HIT；差一点：LOW_SCORE，不是 NONE")
    void lowScoreIsNotNone() {
        assertThat(KnowledgeHitKind.of(List.of(doc(0.82)), 0.6)).isEqualTo(KnowledgeHitKind.HIT);
        assertThat(KnowledgeHitKind.of(List.of(doc(0.52)), 0.6))
                .as("召回到了但依据弱：这一档要能与「一段都没有」分开，否则答案里那句话用不上")
                .isEqualTo(KnowledgeHitKind.LOW_SCORE);
    }

    @Test
    @DisplayName("取最高分而不是第一条：顺序变了也判得对")
    void topScoreWins() {
        assertThat(KnowledgeHitKind.of(List.of(doc(0.41), doc(0.91)), 0.6))
                .as("融合与截断都可能改顺序，拿第一条当最高分会把这一轮误判成低分")
                .isEqualTo(KnowledgeHitKind.HIT);
    }

    @Test
    @DisplayName("一条分数都没有：按 HIT 处理，不读成零分")
    void missingScoresAreNotZero() {
        assertThat(KnowledgeHitKind.of(List.of(doc(null)), 0.6))
                .as("「没给分」不是「分很低」：读成零分会让低分档在半个部署上恒成立")
                .isEqualTo(KnowledgeHitKind.HIT);
    }

    private static Document doc(Double score) {
        return Document.builder().text("段落").score(score).build();
    }
}
