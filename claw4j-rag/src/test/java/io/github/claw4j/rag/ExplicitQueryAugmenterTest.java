package io.github.claw4j.rag;

import io.github.claw4j.rag.config.RagProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 注入给模型的那段话：命中、低分、零命中三档各说什么（ADR-0058 票 01）。
 *
 * <p>这里能钉住的是<b>指令文本</b>，钉不住的是"模型会不会照做"——后者要真模型端到端跑，
 * 不在这一份里。所以每条用例断言的都是"模型拿到的输入里有这句话"，而不是"回答里有这句话"。
 */
@DisplayName("注入模板：三种命中情况各一套说法")
class ExplicitQueryAugmenterTest {

    private static final String HIT_USAGE_MARK = "只答被问到的部分";
    private static final String HEDGE_MARK = "依据不足，建议核实";
    private static final String UNVERIFIABLE_MARK = "无法核实";
    private static final String NO_HITS_MARK = "这一轮没有检索到任何资料";

    @Test
    @DisplayName("有命中：资料照常注入，还是原来那套用法")
    void hitsKeepTheExistingUsage() {
        String text = augment(0.82, 0.6, List.of(doc("退货政策：签收后 7 天内可退", 0.82)))
                .text();

        assertThat(text).contains("退货政策").contains(HIT_USAGE_MARK);
        assertThat(text).doesNotContain(NO_HITS_MARK).doesNotContain(HEDGE_MARK);
    }

    @Test
    @DisplayName("零命中：资料位置写明没查到，并要求对政策类问题说无法核实")
    void noHitsAsksForUnverifiableInsteadOfGuessing() {
        String text = augment(null, null, List.of()).text();

        assertThat(text)
                .as("零命中要说清「没有资料」，而不是留白让模型自己补")
                .contains(NO_HITS_MARK);
        assertThat(text).contains(UNVERIFIABLE_MARK);
        assertThat(text)
                .as("原来那句「无关就按平时的方式回答、不要提资料里没有」不能再出现——它正是编造的入口")
                .doesNotContain("不要提\"资料里没有\"");
    }

    @Test
    @DisplayName("零命中但问的是闲聊：不要求核实，也不许提检索")
    void noHitsDoesNotHijackChitchat() {
        String text = augment(null, null, List.of()).text();

        assertThat(text)
                .as("一条模板同时管两类问题：闲聊那半必须写明「照常回答，不要提检索」")
                .contains("照常回答，不要提");
        assertThat(text)
                .as("知识型那半要独立成条，且带「必须」——否则闲聊那句会把整段读成软约束")
                .contains("涉及政策、价格、流程、时限、条款、资质");
    }

    @Test
    @DisplayName("低分命中：还能引用，但政策与数字要说依据不足")
    void lowScoreAsksForHedgedClaims() {
        String text = augment(0.52, 0.6, List.of(doc("退货政策：签收后 7 天内可退", 0.52))).text();

        assertThat(text).contains(HEDGE_MARK).contains("退货政策");
        assertThat(text).doesNotContain(NO_HITS_MARK);
    }

    @Test
    @DisplayName("没配低分线：0.52 也算命中，不判低分")
    void withoutFloorEverythingCountsAsHit() {
        String text = augment(0.52, null, List.of(doc("退货政策", 0.52))).text();

        assertThat(text).contains(HIT_USAGE_MARK).doesNotContain(HEDGE_MARK);
    }

    @Test
    @DisplayName("改写只动 text：历史与上下文原样带过去")
    void historyAndContextArePreserved() {
        Query query = Query.builder()
                .text("退货几天内可以退")
                .history(List.of(new UserMessage("我上周买的")))
                .context(Map.of("principal", "zhang"))
                .build();

        Query augmented = augmenter(null).augment(query, List.of(doc("7 天", 0.9)));

        assertThat(augmented.history()).hasSize(1);
        assertThat(augmented.context()).containsEntry("principal", "zhang");
        assertThat(augmented.text()).contains("退货几天内可以退");
    }

    private static Query augment(Double topScore, Double floor, List<Document> documents) {
        return augmenter(floor).augment(Query.builder().text("退货几天内可以退").build(), documents);
    }

    private static ExplicitQueryAugmenter augmenter(Double floor) {
        return new ExplicitQueryAugmenter(
                new PromptTemplate(RagAutoConfiguration.promptTemplate(
                        new RagProperties.Answer(true, null, 0.0))),
                RagAutoConfiguration::formatDocuments,
                floor);
    }

    private static Document doc(String text, double score) {
        return Document.builder().text(text).score(score).build();
    }
}
