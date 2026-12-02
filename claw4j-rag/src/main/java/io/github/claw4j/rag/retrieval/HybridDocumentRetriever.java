package io.github.claw4j.rag.retrieval;

import io.github.claw4j.domain.ContextKeys;
import io.github.claw4j.domain.principal.Principal;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.retrieval.join.DocumentJoiner;
import org.springframework.ai.rag.retrieval.search.DocumentRetriever;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 混合检索：向量 + 全文两路，用 {@link WeightedScoreJoiner} 融合（0.7 / 0.3）。
 *
 * <p>两路在同一个类里跑完：{@code RetrievalAugmentationAdvisor.Builder#documentRetriever} 是单值
 * 字段，它交给 {@link DocumentJoiner} 的每个 query 只带一路结果，框架留的"多路"入口在 advisor
 * 这条路上用不到。融合仍走 {@link DocumentJoiner} 接口。
 *
 * <p>判据只剩一条：<b>这一轮有没有身份</b>。原来还问"这个身份能不能看 {@code doc} 这张伪表"，
 * 那是业务数据授权，随权限登记表在 ADR-0030 里整块下线；知识库的细粒度 ACL
 * 属于第二步（记在 ADR 缺口表与 {@code guardrails.md}）。这是<b>行为放宽</b>，测试里显式立了一条
 * （{@code RagTest#anyPrincipalCanRetrieve}），别让它悄悄变化。
 *
 * <p>没有身份就返回空，不抛：那是"说不清是谁"的一条请求，抛出去会让这一轮失败，
 * 正确答案是"像没有知识库那样回答"。
 *
 * <p>一路挂了不影响另一路：向量超时、全文 SQL 报错，各自退化成空列表并 WARN，两路都挂才抛。
 * 检索是回答的依据，"查不到"必须与"没查"分得开。
 */
public class HybridDocumentRetriever implements DocumentRetriever {

    private static final Logger log = LoggerFactory.getLogger(HybridDocumentRetriever.class);

    /** 这一条 span 是哪一路。两个取值，低基数，放标签位。 */
    static final String ATTR_LANE = "claw4j.rag.lane";

    /** 这一路返回几条。与融合后的条数不是一回事：融合会去重，两路之和减掉重复才是候选池。 */
    static final String ATTR_HITS = "claw4j.rag.lane.hits";

    /** 这一路首条的分数；没有分数写 {@code n/a}。向量是余弦、全文是命中次数，两路的刻度不同，别横着比。 */
    static final String ATTR_TOP_SCORE = "claw4j.rag.lane.top_score";

    /** 这一路是不是挂了。挂了仍产出 span——"没召回到"与"挂了"在 trace 上必须是两种样子。 */
    static final String ATTR_FAILED = "claw4j.rag.lane.failed";

    private final DocumentRetriever vector;

    /** 全文那一路。{@code hybrid.enabled=false} 时是 null——不是装了不调用，是不装。 */
    private final DocumentRetriever keyword;

    /**
     * 融合。类型是具体的 {@link WeightedScoreJoiner} 而不是 {@link DocumentJoiner}：加权要知道哪一路
     * 是向量、哪一路是全文，而接口签名里没有这个信息，不该留一个能传任意 joiner 进来的口子。
     */
    private final WeightedScoreJoiner joiner;

    /**
     * 观测注册表。默认 {@link ObservationRegistry#NOOP}：这条链在测试与纯逻辑场景里不需要观测，
     * 而 NOOP 下每个 observation 都是空转，行为与没有它时逐字相同。
     */
    private final ObservationRegistry observations;

    /**
     * 不装观测的构造。
     *
     * @param vector  向量那一路，不能为 null
     * @param keyword 全文那一路，{@code hybrid.enabled=false} 时为 null
     * @param joiner  两路融合，不能为 null
     */
    public HybridDocumentRetriever(DocumentRetriever vector, DocumentRetriever keyword,
                                   WeightedScoreJoiner joiner) {
        this(vector, keyword, joiner, ObservationRegistry.NOOP);
    }

    /**
     * @param vector       向量那一路，不能为 null
     * @param keyword      全文那一路，{@code hybrid.enabled=false} 时为 null
     * @param joiner       两路融合，不能为 null
     * @param observations 观测注册表，可为 null（按 NOOP 处理）
     */
    public HybridDocumentRetriever(DocumentRetriever vector, DocumentRetriever keyword,
                                   WeightedScoreJoiner joiner, ObservationRegistry observations) {
        this.vector = Objects.requireNonNull(vector, "vector");
        this.joiner = Objects.requireNonNull(joiner, "joiner");
        this.keyword = keyword;
        this.observations = observations == null ? ObservationRegistry.NOOP : observations;
    }

    @Override
    public List<Document> retrieve(Query query) {
        if (query == null || query.text() == null || query.text().isBlank()) {
            return List.of();
        }
        if (!permitted(query)) {
            return List.of();
        }
        if (keyword == null) {
            // 只有一路时也要一条 span：否则"没开混合检索"与"全文那一路没召回到"在 trace 上同形。
            List<RuntimeException> failures = new ArrayList<>(1);
            List<Document> hits = attempt(vector, query, "vector", failures, true);
            if (!failures.isEmpty()) {
                throw failures.get(0);
            }
            return hits;
        }

        List<RuntimeException> failures = new ArrayList<>(2);
        List<Document> vectorHits = attempt(vector, query, "vector", failures, false);
        List<Document> keywordHits = attempt(keyword, query, "keyword", failures, false);
        if (failures.size() == 2) {
            // 两路都挂：抛第一个，后面那个只记日志——两个异常叠在一起，调用方也只看得懂一个。
            log.error("知识库两路检索都失败，这一轮按检索失败处理", failures.get(1));
            throw failures.get(0);
        }
        if (vectorHits.isEmpty() && keywordHits.isEmpty()) {
            return List.of();
        }
        List<Document> fused = joiner.join(vectorHits, keywordHits);
        if (log.isDebugEnabled()) {
            // 融合后条数要现算：两路之和减掉的是重复命中的块，那正是"融合有没有起作用"的证据。
            log.debug("知识库「{}」：向量 {} 条、全文 {} 条，融合后 {} 条",
                    query.text(), vectorHits.size(), keywordHits.size(), fused.size());
        }
        return fused;
    }

    /**
     * 跑一路，无论成败都留下一条 span。
     *
     * <p>失败时仍然产出这条 span（{@code failed=true} 加 {@code error.type}）：只留一行 WARN 的话，
     * trace 上这一路是空白，读起来与"这一路返回了 0 条"一模一样，而两者的下一步完全不同
     * ——前者要去看服务，后者要看召回。
     *
     * @param retriever   这一路的检索器
     * @param query       本次检索
     * @param lane        span 上的取值（{@code vector} / {@code keyword}）
     * @param failures    失败的收集处；调用方据此决定"两路都挂"还是"一路挂了照常"
     * @param mustSucceed 只有一路时传 true：日志不能说"按空处理"，因为调用方随后就会抛
     * @return 这一路的结果，失败时是空列表
     */
    private List<Document> attempt(DocumentRetriever retriever, Query query, String lane,
                                   List<RuntimeException> failures, boolean mustSucceed) {
        Observation observation = Observation.createNotStarted("claw4j.rag.lane." + lane, observations)
                .lowCardinalityKeyValue(ATTR_LANE, lane)
                .start();
        try {
            List<Document> found = retriever.retrieve(query);
            List<Document> hits = found == null ? List.of() : found;
            tag(observation, hits, false);
            return hits;
        }
        catch (RuntimeException failure) {
            observation.error(failure);
            tag(observation, List.of(), true);
            failures.add(failure);
            if (mustSucceed) {
                log.warn("知识库{}那一路检索失败", label(lane), failure);
            }
            else {
                log.warn("知识库{}那一路检索失败，这一路按空处理", label(lane), failure);
            }
            return List.of();
        }
        finally {
            observation.stop();
        }
    }

    /**
     * 这一路的结果落到 span 上。
     *
     * @param observation 这一路的 observation
     * @param hits        返回的段落
     * @param failed      是否失败
     */
    private static void tag(Observation observation, List<Document> hits, boolean failed) {
        observation.highCardinalityKeyValue(ATTR_HITS, String.valueOf(hits.size()));
        observation.highCardinalityKeyValue(ATTR_FAILED, String.valueOf(failed));
        Double top = hits.isEmpty() ? null : hits.get(0).getScore();
        observation.highCardinalityKeyValue(ATTR_TOP_SCORE,
                top == null ? "n/a" : String.format(java.util.Locale.ROOT, "%.4f", top));
    }

    /**
     * span 上的取值翻成人看的中文。日志与 trace 用两套词是刻意的：span 要给机器聚合，
     * 日志要给人读，硬凑成一套必然有一边别扭。
     *
     * @param lane {@code vector} 或 {@code keyword}
     * @return 中文标签
     */
    private static String label(String lane) {
        return "keyword".equals(lane) ? "全文" : "向量";
    }

    /**
     * 这一轮有没有身份。
     *
     * <p>读的是 {@link Query#context()}：advisor 在那里放了 {@code ChatClientRequest.context()} 的
     * 副本。有身份就检索——"能看哪些资料"这一层现在没有判据，见类注释。
     *
     * @param query 本次检索
     * @return 有身份时为 true
     */
    private static boolean permitted(Query query) {
        Map<String, Object> context = query.context();
        Object value = context == null ? null : context.get(ContextKeys.PRINCIPAL);
        if (value instanceof Principal) {
            return true;
        }
        log.warn("这一轮没有身份（context 里没有 {}），跳过知识库检索", ContextKeys.PRINCIPAL);
        return false;
    }
}
