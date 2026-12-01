package io.github.claw4j.toolaccess;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.toolsearch.ToolIndex;
import org.springframework.ai.tool.toolsearch.ToolReference;
import org.springframework.ai.tool.toolsearch.ToolSearchRequest;
import org.springframework.ai.tool.toolsearch.ToolSearchResponse;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 索引栈的算术：分组、收窄、规则置顶、名次融合、译文包装。
 *
 * <p>这一份是从 {@code claw4j-agent} 的 {@code ModelAndToolSelectionTest} 里分出来的（ADR-0055
 * 之后它归本模块）。分的时候只带走<b>纯索引逻辑</b>那几段：它们只碰 {@link ToolIndex} 与
 * {@link ToolCategories}，不需要装配、不需要真模型、也不需要库。留在 agent 的那几段验的是
 * "装配出来的那一摞是不是这个形状"，两件事本来就不同一个模块。
 *
 * <p>替身一律比真实实现<b>更严</b>：{@link StubToolIndex} 照 {@code maxResults} 截断，与真索引
 * 一致。宽一点的替身会让"窗口里够不够"这类断言在替身上成立、在真库上不成立。
 */
class ToolIndexStackTest {

    @Test
    @DisplayName("分组：配置优先，否则取名字第一个下划线之前的部分")
    void categoriesComeFromConfigThenNamePrefix() {
        ToolCategories configured = ToolCategories.of(Map.of("file", List.of("Read", "Glob")));

        assertThat(configured.categoryOf("Read")).as("配了就以配置为准").isEqualTo("file");
        assertThat(configured.categoryOf("Glob")).isEqualTo("file");
        assertThat(configured.categoryOf("github_issue_list"))
                .as("名字前缀是第二条来源，不需要任何人维护").isEqualTo("github");
        assertThat(configured.categoryOf("querySales"))
                .as("名字里没有下划线时自成一组——这是部署该配 categories 的信号").isEqualTo("querySales");
        assertThat(configured.categoryOf(null)).as("空名字给空串，不抛").isEmpty();
        assertThat(configured.categoryOf("  ")).isEmpty();
    }

    @Test
    @DisplayName("收窄真的发生，而且收窄之后一页还是满的")
    void categoryFilterNarrowsWithoutShrinkingThePage() {
        ToolCategories categories = ToolCategories.of(Map.of(
                "file", List.of("file_read", "file_write", "file_glob"),
                "web", List.of("web_fetch", "web_search", "web_crawl")));
        List<ToolReference> hits = List.of(
                reference("file_read", 3), reference("web_fetch", 2), reference("file_write", 1),
                reference("web_search", 4), reference("file_glob", 5), reference("web_crawl", 6));
        StubToolIndex inner = new StubToolIndex(hits);
        NamespacedToolIndex index = new NamespacedToolIndex(inner, categories);

        assertThat(names(index, "s", "随便问", "file"))
                .as("还没索引过就不收窄，而不是返回空：空结果会让模型断定「这个组里没有工具」")
                .hasSize(5);

        index.indexTools("s", hits);

        assertThat(names(index, "s", "随便问", "file"))
                .as("先按倍数放大再过滤，否则收窄之后反而凑不满一页")
                .containsExactly("file_read", "file_write", "file_glob");
        assertThat(names(index, "s", "随便问", "web"))
                .containsExactly("web_fetch", "web_search", "web_crawl");
        assertThat(names(index, "s", "随便问", null))
                .as("不传分组就是不过滤")
                .hasSize(5);
    }

    @Test
    @DisplayName("规则命中把点名的工具提到最前，内层命中按原名次跟在后面")
    void rulePutsItsToolFirst() {
        RuleToolIndex index = new RuleToolIndex(
                new StubToolIndex(List.of(reference("file_read", 1), reference("expense_export", 2))),
                List.of(new ToolSearchProperties.Rule("报销|发票", List.of("expense_export"), true)),
                ToolCategories.of(Map.of()));
        index.indexTools("s", List.of(reference("file_read", 1), reference("expense_export", 2)));

        assertThat(names(index, "s", "帮我报销上个月的发票", null))
                .as("「报销」与任何一个工具名都没有字面重合，人写死的断言比让模型猜可靠")
                .containsExactly("expense_export", "file_read");
    }

    @Test
    @DisplayName("规则不命中就原样透传，点名了不存在的工具就跳过，正则写错就抛")
    void rulesStayOutOfTheWay() {
        StubToolIndex delegate = new StubToolIndex(List.of(reference("file_read", 1)));
        RuleToolIndex index = new RuleToolIndex(delegate,
                List.of(new ToolSearchProperties.Rule("报销", List.of("no_such_tool"), true)),
                ToolCategories.of(Map.of()));
        index.indexTools("s", List.of(reference("file_read", 1)));

        ToolSearchResponse quiet = index.search(request("s", "今天天气怎么样", null));
        assertThat(quiet.toolReferences()).extracting(ToolReference::toolName)
                .as("不命中时返回的是内层那一个响应对象，不重建").containsExactly("file_read");

        assertThat(names(index, "s", "要报销", null))
                .as("规则点名了一个当前会话里没有的工具：只增不减，别的一条都不能丢")
                .containsExactly("file_read");

        assertThatThrownBy(() -> new RuleToolIndex(delegate,
                List.of(new ToolSearchProperties.Rule("[未闭合", List.of("file_read"), true)),
                ToolCategories.of(Map.of())))
                .as("正则写错要在构造时炸——启动就红，而不是上线后表现为「这条规则好像没生效」")
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("正则写错");
    }

    @Test
    @DisplayName("keyword-weight 两端各归一端：1 只看关键字，0 只看向量")
    void keywordWeightDecidesWhoWins() {
        ToolCategories categories = ToolCategories.of(Map.of());
        ToolIndex keyword = new StubToolIndex(List.of(reference("kw_only", 1)));
        ToolIndex vector = new StubToolIndex(List.of(reference("vec_only", 1)));

        assertThat(names(HybridToolIndex.of(categories, keyword, vector, 1.0), "s", "随便问", null))
                .containsExactly("kw_only");
        assertThat(names(HybridToolIndex.of(categories, keyword, vector, 0.0), "s", "随便问", null))
                .containsExactly("vec_only");
    }

    @Test
    @DisplayName("融合按名次不按原始分：两路都排前的那条赢，一路独高没用")
    void fusionUsesRanksNotRawScores() {
        ToolCategories categories = ToolCategories.of(Map.of());
        // kw 的原分很高但只有一条；vec 的原分很低但两条都靠前。
        ToolIndex keyword = new StubToolIndex(List.of(reference("both", 0.9)));
        ToolIndex vector = new StubToolIndex(List.of(reference("both", 0.1), reference("vec_only", 0.2)));

        assertThat(names(HybridToolIndex.of(categories, keyword, vector, 0.5), "s", "随便问", null))
                .as("两路分数量纲不同（命中次数 / 余弦），求和要先归一化，而归一化系数每次换模型都得重调")
                .startsWith("both")
                .contains("vec_only");
    }

    @Test
    @DisplayName("译文关着时，入库与检索都走原文，不多造一层")
    void translatedIndexPassesThroughWhenOff() {
        StubToolIndex delegate = new StubToolIndex(List.of(reference("Read", 1)));
        TranslatedVectorIndex index = new TranslatedVectorIndex(delegate,
                ToolDescriptionTranslator.NONE);

        index.indexTools("s", List.of(reference("Read", 1)));

        assertThat(delegate.indexed()).extracting(ToolReference::summary)
                .as("关着时入库的就是原文那一份")
                .containsExactly("Reads a file");
        assertThat(names(index, "s", "随便问", null)).containsExactly("Read");
        assertThat(index.delegate()).isSameAs(delegate);
    }

    private static ToolSearchRequest request(String sessionId, String query, String category) {
        return new ToolSearchRequest(sessionId, query, 5, category);
    }

    private static List<String> names(ToolIndex index, String sessionId, String query, String category) {
        return index.search(request(sessionId, query, category)).toolReferences().stream()
                .map(ToolReference::toolName)
                .toList();
    }

    private static ToolReference reference(String toolName, double score) {
        return reference(toolName, "Reads a file", score);
    }

    private static ToolReference reference(String toolName, String summary, double score) {
        return ToolReference.builder().toolName(toolName).summary(summary)
                .relevanceScore(score).build();
    }

    /** 按顺序交回固定候选，照 {@code maxResults} 截断——替身不该比真实实现更宽松。 */
    private static final class StubToolIndex implements ToolIndex {

        private final List<ToolReference> hits;

        private final List<ToolReference> indexed = new java.util.ArrayList<>();

        StubToolIndex(List<ToolReference> hits) {
            this.hits = List.copyOf(hits);
        }

        List<ToolReference> indexed() {
            return List.copyOf(this.indexed);
        }

        @Override
        public void indexTool(String sessionId, ToolReference toolReference) {
            this.indexed.add(toolReference);
        }

        @Override
        public void indexTools(String sessionId, List<ToolReference> toolReferences) {
            this.indexed.addAll(toolReferences);
        }

        @Override
        public ToolSearchResponse search(ToolSearchRequest toolSearchRequest) {
            int max = toolSearchRequest.maxResults() == null ? 5 : toolSearchRequest.maxResults();
            List<ToolReference> slice = this.hits.stream().limit(max).toList();
            return ToolSearchResponse.builder().toolReferences(slice).totalMatches(slice.size()).build();
        }

        @Override
        public void clearIndex(String sessionId) {
            this.indexed.clear();
        }
    }
}
