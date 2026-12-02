package io.github.claw4j.rag;

import io.github.claw4j.rag.retrieval.KnowledgeHitKind;
import org.springframework.ai.chat.prompt.PromptTemplate;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.generation.augmentation.QueryAugmenter;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * 按「这一轮检索到什么程度」选一套用法，把资料与指令拼进用户消息（ADR-0058 票 01）。
 *
 * <p>为什么不用框架的 {@code ContextualQueryAugmenter}：它只判「上下文空不空」。
 * 空的时候它要么直接回"无法回答"（{@code allowEmptyContext=false}，连"你好"都打死），
 * 要么当作没有资料继续（{@code true}，就是我们原来的样子）——两种都分不出
 * <b>「这一段确实没写」</b>与<b>「检索没命中」</b>。而后者才是编造的高发处。
 *
 * <p>三档只有措辞不同，位置不变：{@code {context}} 仍是唯一注入点，拼装仍只在
 * {@link RagAutoConfiguration#promptTemplate} 一处做——两处拼就会写出两种格式。
 */
public final class ExplicitQueryAugmenter implements QueryAugmenter {

    /** 零命中时占位符里放这一句，而不是留白：留白会让模型以为"资料是空的但也许有"。 */
    static final String NO_HITS_CONTEXT = "（这一轮没有检索到任何资料。）";

    /**
     * 零命中时的用法。
     *
     * <p>关键是<b>分两类问题</b>：闲聊照常（问"你好"不该被要求按资料回答，那是原来的病），
     * 但知识型问题必须说无法核实。第 3 条是这条规则真正的牙齿——没有它，第 2 条只是一句建议。
     */
    static final String NO_HITS_USAGE = """
            1. 这一轮没有检索到任何资料。闲聊、常识、操作指引这类问题，照常回答，不要提"检索"。
            2. 但如果问题涉及政策、价格、流程、时限、条款、资质这些需要依据的内容，必须明确说明「这一轮没有查到相关资料，无法核实」，并建议用户联系人工确认。
            3. 不得用你记忆里的旧数字、旧条款代替资料作答。宁可说无法核实，也不要给一个看起来很确定的答案。
            """;

    /**
     * 低分命中时的用法。
     *
     * <p>不禁止引用（那几段可能就是对的），只要求对"政策/价格/数字"这类断言留余地——
     * 与零命中那档的区别是：这里还有依据，只是依据弱。也正因为弱，才更要点名是哪一段：
     * 用户得能自己回去判断这个"依据不足"到底不足在哪（ADR-0062）。
     */
    static final String LOW_SCORE_USAGE = """
            1. 检索到的资料相关性偏低：可以引用，但引用时必须在句末标它的编号（资料开头有 [1]、[2] 这样的编号）。
            2. 涉及政策、价格、时限、数字的断言，还要说明「依据不足，建议核实」。
            3. 只答被问到的部分；资料里没写的不要补。
            4. 不要在资料之外编造规定、数字或流程。
            """;

    private final PromptTemplate hit;

    private final PromptTemplate lowScore;

    private final PromptTemplate noHits;

    private final Function<List<Document>, String> formatter;

    private final Double lowScoreFloor;

    /**
     * @param hit           有命中时的模板（就是原来那一套）
     * @param formatter     段落排版，注入点只有这里
     * @param lowScoreFloor 低分线，{@code null} 表示不判低分档
     */
    public ExplicitQueryAugmenter(PromptTemplate hit, Function<List<Document>, String> formatter,
                                  Double lowScoreFloor) {
        this.hit = Objects.requireNonNull(hit, "hit");
        this.formatter = Objects.requireNonNull(formatter, "formatter");
        this.lowScoreFloor = lowScoreFloor;
        this.lowScore = new PromptTemplate(RagAutoConfiguration.wrap(LOW_SCORE_USAGE));
        this.noHits = new PromptTemplate(RagAutoConfiguration.wrap(NO_HITS_USAGE));
    }

    /**
     * 拼这一轮的用户消息。
     *
     * @param query     原始查询（历史与 context 原样带过去）
     * @param documents 检索到的段落，可空
     * @return 换过 text 的查询
     */
    @Override
    public Query augment(Query query, List<Document> documents) {
        List<Document> safe = documents == null ? List.of() : documents;
        KnowledgeHitKind kind = KnowledgeHitKind.of(safe, lowScoreFloor);
        String context = safe.isEmpty() ? NO_HITS_CONTEXT : formatter.apply(safe);
        String text = template(kind).render(Map.of("context", context, "query", query.text()));
        // mutate 而不是新建：history 与 context 里装着身份等东西，重建一次就得逐格抄，
        // 抄漏一格的表现是"检索能跑、但拿不到这个人的授权信息"。
        return query.mutate().text(text).build();
    }

    private PromptTemplate template(KnowledgeHitKind kind) {
        return switch (kind) {
            case HIT -> hit;
            case LOW_SCORE -> lowScore;
            case NONE -> noHits;
        };
    }
}
