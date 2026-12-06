package io.github.claw4j.toolaccess;

import org.springframework.ai.tool.toolsearch.ToolIndex;
import org.springframework.ai.tool.toolsearch.ToolReference;
import org.springframework.ai.tool.toolsearch.ToolSearchRequest;
import org.springframework.ai.tool.toolsearch.ToolSearchResponse;

import java.util.List;
import java.util.Objects;

/**
 * 给索引外面包一层：入库与查询时把描述换成「中文 + 原文」。
 *
 * <p>包在索引层而不是工具回调出口：要翻的是索引里那份描述，翻在出口只改了模型看到的那份，
 * 中文 query 照样撞不上英文索引。
 *
 * <p>lucene 与 vector 各包一次（hybrid 的两翼也是），换档不会让"吃不吃译文"变成靠记忆判断的事。
 * 模型看到的仍是原文：中文那一份只用来 embed。
 */
public final class TranslatedVectorIndex implements ToolIndex {

    private final ToolIndex delegate;

    private final ToolDescriptionTranslator translator;

    /**
     * @param delegate   真的向量索引
     * @param translator 翻译器；{@link ToolDescriptionTranslator#NONE} 时整个让位、不做复制
     */
    public TranslatedVectorIndex(ToolIndex delegate, ToolDescriptionTranslator translator) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.translator = Objects.requireNonNull(translator, "translator");
    }

    @Override
    public void indexTool(String sessionId, ToolReference toolReference) {
        this.delegate.indexTool(sessionId,
                this.translator.translateReferences(List.of(toolReference)).getFirst());
    }

    @Override
    public void indexTools(String sessionId, List<ToolReference> toolReferences) {
        this.delegate.indexTools(sessionId, this.translator.translateReferences(toolReferences));
    }

    @Override
    public void clearIndex(String sessionId) {
        this.delegate.clearIndex(sessionId);
    }

    @Override
    public ToolSearchResponse search(ToolSearchRequest toolSearchRequest) {
        return this.delegate.search(toolSearchRequest);
    }

    /** @return 里面那个向量索引，给装配断言与排障用 */
    public ToolIndex delegate() {
        return this.delegate;
    }
}
