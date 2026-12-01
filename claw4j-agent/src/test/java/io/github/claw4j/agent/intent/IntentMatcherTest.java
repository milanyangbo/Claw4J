package io.github.claw4j.agent.intent;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 全文召回那两个纯函数：什么时候不用它、查询串长什么样。
 */
class IntentMatcherTest {

    @Test
    @DisplayName("含中文的原话不走全文召回：无空格文字在 simple 配置下整段是一个 token")
    void chineseTextSkipsFullText() {
        assertThat(IntentMatcher.needsFullScan("我们客户数是多少"))
                .as("拿整句去查，触发词里不会有这一段，召回为零")
                .isTrue();
        assertThat(IntentMatcher.needsFullScan("how many customers"))
                .isFalse();
    }

    @Test
    @DisplayName("全文查询串按任一实词拼 OR：AND 语义一条都召不回")
    void ftsQueryJoinsWordsWithOr() {
        assertThat(IntentMatcher.ftsQuery("How many customers?"))
                .isEqualTo("how | many | customers");
        assertThat(IntentMatcher.ftsQuery("客户数"))
                .as("中文整段是一个词，拼进 OR 也召不回任何触发词")
                .isEqualTo("客户数");
        assertThat(IntentMatcher.ftsQuery("？！ …"))
                .as("没有实词就没有查询串，调用方按\"不过滤\"处理")
                .isNull();
    }
}
