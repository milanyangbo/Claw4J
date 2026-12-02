package io.github.claw4j.rag.retrieval;

import io.github.claw4j.rag.postprocess.RerankDocumentPostProcessor;
import io.github.claw4j.rag.postprocess.TopKDocumentPostProcessor;
import io.github.claw4j.rag.store.RagMetadata;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.postretrieval.document.DocumentPostProcessor;
import org.springframework.ai.rag.retrieval.join.DocumentJoiner;
import org.springframework.ai.rag.retrieval.search.DocumentRetriever;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 检索链路：两路召回 → 融合 → 重排 → 截断到 top-k。
 *
 * <p>线上每轮对话的检索都走这里：{@code RagAutoConfiguration} 把它注册成 bean，
 * {@code RetrievalAugmentationAdvisor} 拿到的 {@code documentRetriever} 就是它。实现
 * {@link DocumentRetriever}，对调用方只留「给前 k 段」一件事。
 *
 * <p>顺序定义在这个类里。把截断调到重排前面、或者漏掉重排，装配代码照样编译、照样启动，没有测试会红，
 * 用户看到的只是答得更差。收成一个对象之后，改顺序会红在 {@code KnowledgeRetrievalTest} 里。
 *
 * <p>链外的 joiner 必须直通，理由见 {@link #passThroughJoiner()}。
 */
public class KnowledgeRetrievalPipeline implements DocumentRetriever {

    /** span 上带前几段的分数。取 5 与默认 top-k 同量级，信号够用、又不让 span 变长几倍。 */
    private static final int SCORES_IN_SPAN = 5;

    /**
     * 两路召回。收具体类型而不是 {@link DocumentRetriever}：这一层的语义就是「向量 + 全文 + 加权融合」，
     * 换掉等于换掉这个类，而不是塞一个别的实现进来。
     */
    private final HybridDocumentRetriever retriever;

    /** 融合（{@link WeightedScoreJoiner} 在检索器内部跑，这一步只做按 id 去重与按融合分排序）。 */
    private final DocumentJoiner joiner;

    /**
     * 重排。没装时为 null——重排可关，截断不可关。
     *
     * <p>它换顺序、把重排分写回 {@code score}，并在配了 {@code rerank.min-score} 时剔掉分数不够的
     * 段落（ADR-0060）。所以这一步之后池子可能变小，{@code top-k} 才接着截——两件事的判据不同：
     * 一个判"够不够相关"，一个判"最多给几段"。
     *
     * <p>收 {@link DocumentPostProcessor} 而不是 {@link RerankDocumentPostProcessor}：这一层只要求
     * 「给一个处理过的列表」，收具体类的话，验这条链就得真发一次 HTTP。
     */
    private final DocumentPostProcessor reranker;

    /**
     * 章节父块回填，没装时为 null。挂在重排之后：先按子块排序，再把最相关的换成父块。
     *
     * <p>它可关（{@code claw4j.rag.parent.enabled}，默认关）：开它等于用 token 换上下文完整度，
     * 段数会变少而每段变长，和 top-k 是两个方向的调整。
     */
    private final DocumentPostProcessor expander;

    /**
     * 唯一截断点。它不跟着重排走：重排可关，「注入几段」不可选（见 {@link TopKDocumentPostProcessor}）。
     */
    private final DocumentPostProcessor truncation;

    /** 观测注册表。没开观测时是 {@link ObservationRegistry#NOOP}，这条链照常跑。 */
    private final ObservationRegistry observations;

    /**
     * 指标注册表，没装时为 null。与 span 分开：span 回答「这一次召回了什么」，
     * 指标回答「这一小时命中率掉了没有」——后者要的是趋势与告警，逐条点开看不了。
     */
    private final MeterRegistry meters;

    /** 最终留几段。只用于打在 span 上——读 trace 的人要能一眼看出"配的是 10 段"。 */
    private final int topK;

    /**
     * 索引是哪一版。为 null 时这条属性不写——不知道就不要写，写个空串会被读成"索引是空的"。
     *
     * <p>为什么用 {@link java.util.function.Supplier} 而不是直接收一个值：索引在启动后台同步，
     * 装配这一刻还没同步完，收值只能收到"还没好"。
     */
    private final java.util.function.Supplier<String> indexIdentity;

    /**
     * 由四段部件拼出这条链。
     *
     * @param retriever 两路召回
     * @param joiner    去重与按融合分排序
     * @param reranker  重排，没装时传 null
     * @param topK      最终留几段
     */
    public KnowledgeRetrievalPipeline(HybridDocumentRetriever retriever, DocumentJoiner joiner,
                                      DocumentPostProcessor reranker, int topK) {
        this(retriever, joiner, reranker, null, topK);
    }

    /**
     * 带父块回填的完整链。
     *
     * @param retriever 两路召回
     * @param joiner    去重与按融合分排序
     * @param reranker  重排，没装时传 null
     * @param expander  章节父块回填，没装时传 null
     * @param topK      最终留几段
     */
    public KnowledgeRetrievalPipeline(HybridDocumentRetriever retriever, DocumentJoiner joiner,
                                      DocumentPostProcessor reranker, DocumentPostProcessor expander,
                                      int topK) {
        this(retriever, joiner, reranker, expander, topK, ObservationRegistry.NOOP);
    }

    /**
     * 带观测的完整链。
     *
     * <p>检索这一段原来在 trace 里是空白：外层只有 {@code retrieval_augmentation} 一个 advisor span，
     * 召回了几段、分数多少、重排花了多久全靠拿相邻 span 相减倒推。这一层自己起一条
     * {@code claw4j.rag.retrieve}，把过程里的数字挂上去。
     *
     * @param retriever    两路召回
     * @param joiner       去重与按融合分排序
     * @param reranker     重排，没装时传 null
     * @param expander     章节父块回填，没装时传 null
     * @param topK         最终留几段
     * @param observations 观测注册表，可为 null（按 {@link ObservationRegistry#NOOP} 处理）
     */
    public KnowledgeRetrievalPipeline(HybridDocumentRetriever retriever, DocumentJoiner joiner,
                                      DocumentPostProcessor reranker, DocumentPostProcessor expander,
                                      int topK, ObservationRegistry observations) {
        this(retriever, joiner, reranker, expander, topK, observations, null);
    }

    /**
     * 带指标的那一个。指标是可选件：给 null 就只上 span，这条链的行为一个字都不变——
     * 与「装了就记、没装就什么都不做」是同一套写法，不是两种执行路径。
     *
     * @param retriever    两路召回
     * @param joiner       去重与按融合分排序
     * @param reranker     重排，没装时传 null
     * @param expander     章节父块回填，没装时传 null
     * @param topK         最终留几段
     * @param observations 观测注册表，可为 null（按 {@link ObservationRegistry#NOOP} 处理）
     * @param meters       指标注册表，可为 null（不记指标）
     */
    public KnowledgeRetrievalPipeline(HybridDocumentRetriever retriever, DocumentJoiner joiner,
                                      DocumentPostProcessor reranker, DocumentPostProcessor expander,
                                      int topK, ObservationRegistry observations, MeterRegistry meters) {
        this(retriever, joiner, reranker, expander, topK, observations, meters, null);
    }

    /**
     * 带索引身份的那一个。身份是回调而不是值：索引由启动后的后台同步建立，装配这一刻还没有。
     *
     * @param retriever     两路召回
     * @param joiner        去重与按融合分排序
     * @param reranker      重排，没装时传 null
     * @param expander      章节父块回填，没装时传 null
     * @param topK          最终留几段
     * @param observations  观测注册表，可为 null（按 {@link ObservationRegistry#NOOP} 处理）
     * @param meters        指标注册表，可为 null（不记指标）
     * @param indexIdentity 索引身份的取值方式，没装时传 null 或返回 null
     */
    public KnowledgeRetrievalPipeline(HybridDocumentRetriever retriever, DocumentJoiner joiner,
                                      DocumentPostProcessor reranker, DocumentPostProcessor expander,
                                      int topK, ObservationRegistry observations, MeterRegistry meters,
                                      java.util.function.Supplier<String> indexIdentity) {
        this.retriever = Objects.requireNonNull(retriever, "retriever");
        this.joiner = Objects.requireNonNull(joiner, "joiner");
        this.reranker = reranker;
        this.expander = expander;
        this.truncation = new TopKDocumentPostProcessor(topK);
        this.topK = topK;
        this.observations = observations == null ? ObservationRegistry.NOOP : observations;
        this.meters = meters;
        this.indexIdentity = indexIdentity;
    }

    /**
     * 走完线上那条链，返回最终注入提示词的段落。
     *
     * @param query 本次查询，context 里必须带身份
     * @return 前 {@code topK} 段，按名次
     */
    @Override
    public List<Document> retrieve(Query query) {
        Observation observation = Observation.createNotStarted("claw4j.rag.retrieve", observations)
                .lowCardinalityKeyValue("claw4j.rag.rerank", String.valueOf(reranker != null))
                .highCardinalityKeyValue("claw4j.rag.top_k", String.valueOf(topK))
                .start();
        tagIndexIdentity(observation);
        try {
            Stage stage = run(query);
            List<Document> pool = stage.pool();
            List<Document> injected = truncation.process(query, pool);
            observation.highCardinalityKeyValue("claw4j.rag.recalled", String.valueOf(stage.recalled()));
            observation.highCardinalityKeyValue("claw4j.rag.candidates", String.valueOf(pool.size()));
            observation.highCardinalityKeyValue("claw4j.rag.injected", String.valueOf(injected.size()));
            if (!injected.isEmpty()) {
                Double top = injected.get(0).getScore();
                observation.highCardinalityKeyValue("claw4j.rag.top_score",
                        top == null ? "n/a" : String.format(java.util.Locale.ROOT, "%.4f", top));
                // 前几段的分数一起打：只有首段分数时，「第二段是不是也差不多」看不出来，
                // 而截断到 top-k 的决定恰恰靠这个分布（票 01）。
                observation.highCardinalityKeyValue("claw4j.rag.scores", scores(injected));
                // 命中了哪几篇。分数看得出高低，看不出「排第一的是旧版制度而不是当前合同」；
                // 而且它不看 capture-content：文档标识不是正文，关掉内容捕获时最需要的恰恰是它。
                observation.highCardinalityKeyValue("claw4j.rag.docs", documents(injected));
                observation.highCardinalityKeyValue("claw4j.rag.injected_chars",
                        String.valueOf(injected.stream().mapToInt(d -> d.getText() == null ? 0 : d.getText().length()).sum()));
            }
            recordRetrieval(stage, injected);
            return injected;
        } finally {
            observation.stop();
        }
    }

    /**
     * 召回之后的中间态。
     *
     * <p>两个数字要分开带出来：「两路召回了几条」与「过完重排阈值还剩几条」。只看后者的话，
     * 「阈值配高了把结果剔光」与「一次都没召回」在指标上是同一件事——而后者是最该告警的一条，
     * 前者只是配置问题（ADR-0060）。
     *
     * @param recalled 两路召回、去重融合之后的条数，剔之前
     * @param pool     候选池：融合 + 重排（含按分剔）+ 父块回填之后
     */
    private record Stage(int recalled, List<Document> pool) {
    }

    /**
     * 注入那几段的分数，前 {@value #SCORES_IN_SPAN} 条、两位小数、逗号分隔。
     *
     * <p>为什么只取前几条：它是给人一眼看趋势的，不是全量数据。整串塞进 span 会让它变长几倍，
     * 而排在末尾的那些分数本来也不会改变「这次检索得好不好」的判断。
     *
     * <p>没有分数的段落写 {@code n/a}，不写 0——0 会被读成「相关度为零」，那是另一件事。
     *
     * @param documents 最终注入的段落，按名次
     * @return 例如 {@code 0.82,0.74,0.61}
     */
    private static String scores(List<Document> documents) {
        int limit = Math.min(documents.size(), SCORES_IN_SPAN);
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < limit; i++) {
            Double score = documents.get(i).getScore();
            if (i > 0) {
                out.append(',');
            }
            out.append(score == null ? "n/a" : String.format(java.util.Locale.ROOT, "%.2f", score));
        }
        return out.toString();
    }

    /**
     * 这次检索看到的是哪一版索引。
     *
     * <p>不写时留空，不写 {@code unknown}：那个词会被聚合当成一种取值，而"没装"与"不知道"
     * 是两件事——前者是这个部署没有这一层，后者是该有却没有。
     *
     * @param observation 检索的 observation
     */
    private void tagIndexIdentity(Observation observation) {
        if (indexIdentity == null) {
            return;
        }
        String identity;
        try {
            identity = indexIdentity.get();
        }
        catch (RuntimeException failure) {
            // 取身份失败不该让检索失败：它是归因用的，不是检索的一部分。
            return;
        }
        if (identity != null && !identity.isBlank()) {
            observation.highCardinalityKeyValue("claw4j.rag.index", identity);
        }
    }

    /**
     * 注入那几段是"谁"，前 {@value #SCORES_IN_SPAN} 条、逗号分隔，格式 {@code 出处@分数}。
     *
     * <p>出处用的是 {@link RagMetadata#citation}，与提示词里 {@code [1] 路径 第 N 段} 那一行
     * <b>同一个拼法</b>：trace 上看到的名字与模型引用的编号能对上，才谈得上"回原文"。
     *
     * <p>正文一个字都不进来。这个属性的用途是归因，不是留底；留底有存档那一层，
     * 而它要显式打开。
     *
     * <p>没有出处的段落退回文档 id：id 不好读，但比"前五段里有一条是空的"强——
     * 空串会被读成"这一段没有来源"，那是另一回事。
     *
     * @param documents 最终注入的段落，按名次
     * @return 例如 {@code a.md 第 1 段@0.82, b.md 第 3 段@0.74}
     */
    private static String documents(List<Document> documents) {
        int limit = Math.min(documents.size(), SCORES_IN_SPAN);
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < limit; i++) {
            Document document = documents.get(i);
            if (i > 0) {
                out.append(", ");
            }
            String citation = RagMetadata.citation(document);
            // 换行会把一条属性拆成两条来读；路径里的空白也压成一个空格，免得同一条在别处对不上。
            String name = citation.isBlank() ? String.valueOf(document.getId()) : citation;
            out.append(name.replaceAll("\\s+", " ").trim());
            Double score = document.getScore();
            out.append('@').append(score == null ? "n/a"
                    : String.format(java.util.Locale.ROOT, "%.2f", score));
        }
        return out.toString();
    }

    /**
     * 把 span 上已有的三个数字记成指标。**判定标准与 span 完全一致**：
     * 空召回判的是<b>召回条数</b>（剔之前），不是候选池，也不是截断后的注入数——池里有八段但
     * top-k 截成 0 是配置问题；池里有八段、被重排阈值剔成 0 也是配置问题；两者都不是"没召回"，
     * 混进同一条计数会让最该告警的那个信号失真。
     *
     * <p>top_score 只在有 score 时记：分数缺失意味着这一路没给分，记 0 会被读成"排第一的
     * 相关度为零"，比不记更误导。
     *
     * @param stage    召回与候选池
     * @param injected 最终注入提示词的段落
     */
    private void recordRetrieval(Stage stage, List<Document> injected) {
        if (meters == null) {
            return;
        }
        // 注入数**每轮都记**，空召回那一轮也记 0：只记非零的话，这个分布会系统性地偏高，
        // 而"这一段注入数掉了"恰恰可能是"开始什么都召回不到"造成的。
        DistributionSummary.builder("claw4j.rag.injected")
                .description("这一轮实际注入提示词的段落数")
                .baseUnit("documents")
                .register(meters)
                .record(injected.size());
        if (stage.recalled() == 0) {
            Counter.builder("claw4j.rag.empty_recall")
                    .description("一次都没召回：两路都空。这是最该告警的一条")
                    .register(meters)
                    .increment();
            return;
        }
        if (injected.isEmpty()) {
            return;
        }
        Double top = injected.get(0).getScore();
        if (top == null) {
            return;
        }
        DistributionSummary.builder("claw4j.rag.top_score")
                .description("排第一那段的分数；重排开着时是重排分，否则是融合分")
                .register(meters)
                .record(top);
    }

    /**
     * 重排之后、截断之前的完整候选池。
     *
     * <p>给评测用：截到 top-k 之后，报告只能说「缺的那段不在前 5 条」，而「排第 9」与「压根不在
     * 候选里」要改的地方完全不同（一个是 top-k 或重排，一个是切块或召回）。
     *
     * <p>评分侧按 k 截之后再算：k 不超过 top-k 时，这里的 Recall@k 就是模型真正看到的那几段；
     * k 更大时它只是候选池里的名次，模型的上下文并没有那么长。
     *
     * @param query 本次查询
     * @return 候选池，按重排后的名次
     */
    public List<Document> candidates(Query query) {
        return run(query).pool();
    }

    /**
     * 走一遍召回 → 融合 → 重排 → 回填，把中间态一起带出来。
     *
     * @param query 本次查询
     * @return 召回条数与候选池
     */
    private Stage run(Query query) {
        Objects.requireNonNull(query, "query");
        List<Document> hits = retriever.retrieve(query);
        if (hits.isEmpty()) {
            // 空结果不往下走：joiner 与重排对空列表都是空操作，但重排会白记一行 DEBUG，
            // 而"这一轮什么都没召回"与"召回了但被排到最后"是两件要分开看的事。
            return new Stage(0, List.of());
        }
        List<Document> ordered = joiner.join(Map.of(query, List.of(hits)));
        int recalled = ordered.size();
        if (reranker != null) {
            ordered = reranker.process(query, ordered);
        }
        ordered = expander == null ? ordered : expander.process(query, ordered);
        return new Stage(recalled, ordered);
    }

    /**
     * 链外那个 joiner：只把一路结果摊平，不去重、不排序。
     *
     * <p>用它的前提是「一个 query 只有一路结果」，而这正是本链的形状（两路已经在
     * {@link HybridDocumentRetriever} 里合成一路）。默认的 {@code ConcatenationDocumentJoiner}
     * 在这里是有害的：它按 {@code score} 倒序，而重排不改 score。
     *
     * @return 直通 joiner
     */
    public static DocumentJoiner passThroughJoiner() {
        // 两层列表：外层是每个 query，内层是这一轮几路检索各自的结果。摊平就是全部段落，
        // 顺序原样沿用——不 collect 到 Map 再取出，那种写法会按 id 去重并重新排序。
        return documents -> documents.values().stream()
                .flatMap(lanes -> lanes.stream().flatMap(List::stream))
                .toList();
    }
}
