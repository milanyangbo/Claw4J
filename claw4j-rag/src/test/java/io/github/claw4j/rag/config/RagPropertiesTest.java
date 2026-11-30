package io.github.claw4j.rag.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 词项开关与规则的配置绑定。
 *
 * <p>单测 {@code KeywordDocumentRetrieverTest} 验的是"给了这组规则会怎么切"，
 * 这里验的是"配置里的那几行能不能真的走到规则里去"。两件事分开测，是因为它们错起来不一样：
 * 切错了会让检索变差，绑定错了会让配置悄无声息地不生效——后者在结果上表现为"改了配置没反应"，
 * 而没有人会怀疑是绑定。
 *
 * <p>八项挂在 {@code keyword.substring} 下面，与 {@code engine} 分开：切到 bm25 之后那些规则
 * 一个字都不生效，平铺会让人以为还能调。
 *
 * <p>2026-11-30 与原 {@code KeywordEngineTest} 合并（两份文件都在测同一个开关，一份走构造器、
 * 一份走绑定）。合并时删掉三条旧的构造器级用例——它们各自被下面某条绑定级用例**完整覆盖**：
 * 「不配就是 substring」被 {@code emptyConfigKeepsTheOldBehaviour}（它还要解引用 {@code substring()}，
 * 返回 null 会当场 NPE）、「配 bm25 就认」被 {@code bindsEngineAndFallsBackToSubstring}、
 * 「拼错启动即抛」被 {@code rejectsUnknownEngineAtStartup}（后者还钉了整句报错文本）。
 * 绑定那条更强：它证的是**配置真能走到规则里**，而不只是构造器认这个值。
 */
class RagPropertiesTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(BindOnly.class);

    @EnableConfigurationProperties(RagProperties.class)
    static class BindOnly {
    }

    @Test
    @DisplayName("八项都能绑上，没配的项回落到默认值")
    void bindsConfiguredKeysAndFallsBack() {
        runner.withPropertyValues(
                        "claw4j.rag.keyword.substring"
                                + ".short-model-pattern=(?<![A-Za-z0-9])[A-Za-z]{2}-\\d{2}(?![A-Za-z0-9])",
                        "claw4j.rag.keyword.substring.max-anchors=6",
                        "claw4j.rag.keyword.substring.whole-weight=5")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    RagProperties.Keyword.Substring substring =
                            context.getBean(RagProperties.class).keyword().substring();

                    assertThat(substring.shortModelPattern()).contains("{2}");
                    assertThat(substring.maxAnchors()).isEqualTo(6);
                    assertThat(substring.wholeWeight()).isEqualTo(5);
                    assertThat(substring.bigramWeight())
                            .as("没配的项要用默认值，不能被绑成 0")
                            .isEqualTo(RagProperties.Keyword.Substring.DEFAULT_BIGRAM_WEIGHT);
                    assertThat(substring.anchorPattern())
                            .isEqualTo(RagProperties.Keyword.Substring.DEFAULT_ANCHOR_PATTERN);
                });
    }

    @Test
    @DisplayName("引擎能绑上：配 bm25 就走 BM25，不配就是 substring")
    void bindsEngineAndFallsBackToSubstring() {
        runner.withPropertyValues("claw4j.rag.keyword.engine=bm25")
                .run(context -> {
                    RagProperties.Keyword keyword = context.getBean(RagProperties.class).keyword();

                    assertThat(keyword.engine()).isEqualTo(RagProperties.Keyword.ENGINE_BM25);
                    assertThat(keyword.isBm25()).isTrue();
                });

        runner.run(context -> assertThat(context.getBean(RagProperties.class).keyword().isBm25())
                .as("一行不配时还是 substring：升级后行为不变")
                .isFalse());
    }

    @Test
    @DisplayName("引擎拼错：启动失败，不是静默回落")
    void rejectsUnknownEngineAtStartup() {
        runner.withPropertyValues("claw4j.rag.keyword.engine=bm2")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure())
                            .hasRootCauseMessage("claw4j.rag.keyword.engine 只能是 substring 或 bm25，收到：bm2");
                });
    }

    @Test
    @DisplayName("一行都不配：八项全是默认值，与配置化之前写死在代码里的那套一致")
    void emptyConfigKeepsTheOldBehaviour() {
        runner.run(context -> {
            RagProperties.Keyword.Substring substring =
                    context.getBean(RagProperties.class).keyword().substring();

            assertThat(substring.anchorPattern())
                    .isEqualTo(RagProperties.Keyword.Substring.DEFAULT_ANCHOR_PATTERN);
            assertThat(substring.shortModelPattern())
                    .isEqualTo(RagProperties.Keyword.Substring.DEFAULT_SHORT_MODEL_PATTERN);
            assertThat(substring.maxAnchors()).isEqualTo(4);
            assertThat(substring.maxTerms()).isEqualTo(12);
            assertThat(substring.wholeMaxChars()).isEqualTo(12);
            assertThat(substring.wholeWeight()).isEqualTo(3);
            assertThat(substring.bigramWeight()).isEqualTo(1);
        });
    }

    @Test
    @DisplayName("大小写与两侧空白不计：配置里写成 BM25 不该变成启动失败")
    void trimsAndLowercases() {
        assertThat(withEngine("  BM25  ").engine()).isEqualTo(RagProperties.Keyword.ENGINE_BM25);
        assertThat(withEngine("SubString").engine()).isEqualTo(RagProperties.Keyword.ENGINE_SUBSTRING);
    }

    @Test
    @DisplayName("空白当作没配：空串不该被当成一个非法引擎")
    void blankMeansDefault() {
        assertThat(withEngine("   ").engine()).isEqualTo(RagProperties.Keyword.ENGINE_SUBSTRING);
        assertThat(withEngine(null).engine()).isEqualTo(RagProperties.Keyword.ENGINE_SUBSTRING);
    }

    /** 只改引擎，substring 那一节传 null（走默认）——这样断言失败时不会混进"正则被我改了"。 */
    private static RagProperties.Keyword withEngine(String engine) {
        return new RagProperties.Keyword(engine, null);
    }
}
