package io.github.claw4j.rag.postprocess;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.Query;
import org.springframework.ai.rag.postretrieval.document.DocumentPostProcessor;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 重排：调重排端点（默认通义的 {@code qwen3-rerank}），写回分数，按阈值剔除。
 *
 * <p>模型名、端点、超时、候选数、阈值全部来自 {@link Settings}（{@code claw4j.rag.rerank.*}），
 * 这个类里不写死任何一个：换模型是配置的事，不是改代码的事。
 *
 * <p>直接调 HTTP，是因为 Spring AI 2.0.2 没有 rerank 类型：BOM 里没有模块，jar 里也没有
 * {@code RerankModel} 这样的接口。所以"实现框架的 rerank 接口"这条路不成立，只能在框架留的
 * {@link DocumentPostProcessor} 槽位里自己发请求。这是本项目唯一一处"框架没有、直接调 HTTP"
 * 的能力，记账在 {@code docs/design/knowledge-retrieval.md} 第六节。
 *
 * <p>用 JDK 的 {@code HttpClient} 而不是 RestClient：{@code claw4j-agent} 的 classpath 上没有
 * {@code spring-web}，为一个调用引一整个 web 模块不值得，而 Jackson 本来就在。
 *
 * <h2>为什么写回与剔除在同一个类里（ADR-0060）</h2>
 *
 * <p>剔除的依据只有一条：<b>这次服务到底给分了没有</b>。那是重排器的内部事实。拆成两个类就得靠
 * 调用方转述"这一轮有没有分"，而转述错的表现是拿融合分去撞重排分的阈值——一次端点抖动让检索
 * 整批消失，日志里只有一行 WARN。
 *
 * <p>所以 {@code process()} 的每条路径自己决定剔不剔：只有走到"拿到分数"那一条才写回、才剔；
 * 中断与失败按 {@code on-failure} 处理；没有凭据是"这个部署没开重排"，不是故障。
 *
 * <h2>失败为什么默认抛</h2>
 *
 * <p>上一版是"失败一律原样返回"，理由是重排是排序优化、挂掉时结果必须还在。那个理由只在
 * <b>重排只排序</b>时成立。一旦它承担了筛选（{@code min-score > 0}），失败就意味着"该剔的没剔"：
 * 同一份部署，端点正常时注入 3 段相关段落，端点抖动时注入 10 段、其中 7 段不相关——而回答仍然
 * 长得像模像样。这是典型的静默降级，正是 ADR-0058 想消掉的那类形状。
 *
 * <p>代价是明确的：重排是外部服务，它抖动时这一轮对话会失败。要"宁可降级也要答"的部署，把
 * {@code claw4j.rag.rerank.on-failure} 配成 {@code fallback}，那时退回原顺序、不写回、不剔。
 *
 * <p>上限：它是专用 reranker，给的是 query 与文档的相关性分，可解释、可截断，但不判断"这段能不能
 * 回答问题"——段落写得含糊、缺前提条件，它照样可能给高分。所以回答仍要带出处，让人回去看原文。
 */
public class RerankDocumentPostProcessor implements DocumentPostProcessor {

    private static final Logger log = LoggerFactory.getLogger(RerankDocumentPostProcessor.class);

    private final HttpClient http;

    private final ObjectMapper json;

    private final Settings settings;

    /** 每次请求现取：真值不进字段（P08 的同一条约束）。取不到时降级为不重排。 */
    private final Supplier<String> apiKey;

    /**
     * @param http     HTTP 客户端
     * @param json     JSON 编解码
     * @param settings 端点、模型、超时、候选数、阈值与失败策略
     * @param apiKey   取凭据真值的入口，每次请求现取
     */
    public RerankDocumentPostProcessor(HttpClient http, ObjectMapper json, Settings settings,
                                       Supplier<String> apiKey) {
        this.http = Objects.requireNonNull(http, "http");
        this.json = Objects.requireNonNull(json, "json");
        this.settings = Objects.requireNonNull(settings, "settings");
        this.apiKey = Objects.requireNonNull(apiKey, "apiKey");
    }

    @Override
    public List<Document> process(Query query, List<Document> documents) {
        if (documents == null || documents.isEmpty()) {
            return List.of();
        }
        // 送进重排的条数由配置定：候选池比最终条数大，但没必要把整池都发过去（每次都是一次
        // HTTP + 一次计费）。顺序是上游融合给的，所以"取前 N 条"就是"融合后最靠前的 N 条"。
        List<Document> pool = documents.size() > settings.candidates()
                ? List.copyOf(documents.subList(0, settings.candidates()))
                : documents;
        // 一条候选没有"顺序"可排；两条以下重排也不可能改变集合内容。这时也没有分可判，
        // 所以阈值同样不生效——"没分就不剔"是这一整类的统一规则。
        if (pool.size() < 2 || query == null || query.text() == null || query.text().isBlank()) {
            return pool;
        }
        try {
            List<Result> results = rerank(query.text(), pool);
            Ranked ranked = rank(pool, results);
            List<Document> kept = cut(ranked);
            // 重排唯一可观察的结果曾经只是"顺序变了没有"。现在多一个数字：剔掉几段。
            // 不留这一行，阈值配高了只能靠"回答变差"发现。
            log.debug("重排完成：候选 {} 条，有分 {} 条，服务返回 {} 条，注入 {} 段，前三条 {} → {}",
                    pool.size(), ranked.scored(), results.size(), kept.size(),
                    pool.stream().limit(3).map(Document::getId).toList(),
                    kept.stream().limit(3).map(Document::getId).toList());
            return kept;
        }
        catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return failed("重排被中断", interrupted, pool);
        }
        catch (Exception failure) {
            return failed("重排失败", failure, pool);
        }
    }

    /**
     * 这一轮怎么收场。
     *
     * <p>两个分支的差别不是"要不要记日志"，而是<b>这一轮算不算失败</b>：{@code fail} 时抛出，
     * 让上层的检索失败（用户的这一轮对话失败）；{@code fallback} 时退回原顺序，<b>不写回、不剔</b>，
     * 因为此刻手上的分数还是融合分，拿它判重排阈值没有意义。
     *
     * @param what    出事的环节
     * @param failure 原因
     * @param pool    候选池，失败时原样返回它
     * @return {@code fallback} 下的候选池
     */
    private List<Document> failed(String what, Exception failure, List<Document> pool) {
        if (settings.failFast()) {
            throw new IllegalStateException(what + "（" + failure.getClass().getSimpleName() + "）："
                    + failure.getMessage(), failure);
        }
        log.warn("{}，这一轮按候选原顺序继续（on-failure=fallback）：{}", what, failure.getMessage());
        return pool;
    }

    private List<Result> rerank(String text, List<Document> documents) throws Exception {
        String key = apiKey.get();
        if (key == null || key.isBlank()) {
            // 装配时已经探过一次（缺就在启动期失败），走到这里只可能是"启动时有、后来没了"：
            // 轮换窗口、属性被改、密钥被吊销。那是故障，不是"这个部署没开重排"，
            // 所以按 on-failure 处理，不静默跳过。
            throw new IllegalStateException("重排凭据在运行期取不到（启动时是可解析的）");
        }
        String body = json.writeValueAsString(new Request(settings.model(), text,
                documents.stream().map(Document::getText).toList(),
                documents.size(), false));
        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(settings.url()))
                .timeout(settings.timeout())
                .header("Authorization", "Bearer " + key)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        if (response.statusCode() != 200) {
            // 只记状态码，不记 body：错误响应里可能回显请求内容（我们刚把整段文档发过去了）。
            throw new java.io.IOException("重排端点返回 " + response.statusCode());
        }
        Response parsed = json.readValue(response.body(), Response.class);
        if (parsed == null || parsed.results() == null) {
            // 缺 results 是失败，不是"没有相关段落"：后者会回一个空数组。
            throw new java.io.IOException("重排响应里没有 results");
        }
        return parsed.results();
    }

    /**
     * 按返回的下标重排，并把分数写回。
     *
     * <p>下面每一种"不合法的返回"都只丢那一项，不整体放弃：服务给出半个答案时，丢掉的部分按原顺序
     * 补在后面，比整轮不重排更接近用户预期。一条都不可用时才退回原顺序。
     *
     * <p>被点到的候选分数<b>一定</b>排在前面（见 {@link Ranked#scored()}），因为补在后面的那些
     * 拿的是融合分，两个量纲不能混在一起判阈值。
     *
     * @param documents 候选池
     * @param results   服务返回的下标与分数
     * @return 重排后的列表（前 {@code scored} 条有重排分）
     */
    private Ranked rank(List<Document> documents, List<Result> results) {
        if (results.isEmpty()) {
            return new Ranked(documents, 0);
        }
        List<Document> reordered = new ArrayList<>(documents.size());
        Set<Integer> taken = new HashSet<>();
        for (Result result : results) {
            if (result == null) {
                continue;
            }
            int index = result.index();
            if (index < 0 || index >= documents.size() || !taken.add(index)) {
                continue;
            }
            // 写回而不是另存：下游判低分档、打 span、记指标读的都是 getScore()，
            // 留两份就得再多一条"读哪份"的规矩（ADR-0060）。
            reordered.add(documents.get(index).mutate().score(result.relevanceScore()).build());
        }
        if (reordered.isEmpty()) {
            return new Ranked(documents, 0);
        }
        int scored = reordered.size();
        // 没被点到的候选按原顺序补在后面——它们的名次本来就在末尾。
        for (int index = 0; index < documents.size(); index++) {
            if (taken.add(index)) {
                reordered.add(documents.get(index));
            }
        }
        return new Ranked(reordered, scored);
    }

    /**
     * 剔掉分数不够的段落。
     *
     * <p>只判前 {@code scored} 条：它们才有重排分。补在后面的候选拿的是融合分，
     * <b>没有依据说它不相关</b>——这是"重排失败不剔"那条规则在条目级的同一条。
     *
     * <p>剔空是合法结果，不回填：这一轮就是"没有够相关的段落"，下游落
     * {@code KnowledgeHitKind.NONE}，模型被要求说"无法核实"。这正是这个开关想要的东西。
     *
     * @param ranked 重排后的候选，前 {@code scored} 条带重排分
     * @return 过线的段落；没配阈值或没有分时原样返回
     */
    private List<Document> cut(Ranked ranked) {
        double floor = settings.minScore();
        if (floor <= 0 || ranked.scored() == 0) {
            return ranked.documents();
        }
        List<Document> head = ranked.documents().subList(0, ranked.scored());
        List<Document> kept = new ArrayList<>(head.size());
        for (Document document : head) {
            Double score = document.getScore();
            if (score == null || score >= floor) {
                kept.add(document);
            }
        }
        int dropped = head.size() - kept.size();
        if (dropped == 0) {
            return ranked.documents();
        }
        kept.addAll(ranked.documents().subList(ranked.scored(), ranked.documents().size()));
        return List.copyOf(kept);
    }

    /**
     * 重排后的候选池。
     *
     * @param documents 按重排名次排好的段落
     * @param scored    前多少条带重排分；其余是服务没点到的，分数仍是融合分
     */
    private record Ranked(List<Document> documents, int scored) {
    }

    /**
     * 重排的配置。
     *
     * <p>收成一个对象而不是八个参数：{@code candidates}、{@code minScore} 与 {@code failFast}
     * 挨在一起时，按位置传参一次错位就是"阈值当成了条数"，而编译照样过。
     *
     * @param url        完整端点
     * @param model      rerank 模型名
     * @param timeout    超时
     * @param candidates 送进重排的条数，至少 1
     * @param minScore   重排分下限，{@code 0} = 不剔
     * @param failFast   {@code true} = 失败抛出；{@code false} = 退回原顺序
     */
    public record Settings(String url, String model, Duration timeout, int candidates, double minScore,
                           boolean failFast) {

        public Settings {
            Objects.requireNonNull(url, "url");
            Objects.requireNonNull(model, "model");
            Objects.requireNonNull(timeout, "timeout");
            candidates = Math.max(1, candidates);
        }
    }

    /**
     * 请求体。字段名用注解钉死：端点是 OpenAI 兼容格式，snake_case 是它的契约。
     *
     * @param model           模型名
     * @param query           用户问题
     * @param documents       候选正文
     * @param topN            要返回几条
     * @param returnDocuments 是否回传正文，本类固定 false
     */
    record Request(String model, String query, List<String> documents,
                   @JsonProperty("top_n") int topN,
                   @JsonProperty("return_documents") boolean returnDocuments) {
    }

    /**
     * 响应体。只要 {@code results}：文本已经有了，{@code return_documents=false} 让它别回传。
     *
     * <p>{@code ignoreUnknown}: 端点是 OpenAI 兼容格式，除了 {@code results} 还会回
     * {@code object} / {@code id} / {@code model} / {@code usage}。这一条用注解钉死、不靠默认值：
     * 只声明 {@code results} 的 record 一旦不容忍多余字段，一次成功的重排会被当成解析失败、
     * 静静退回原顺序——<b>功能从来没见过效果，而日志里只有一行 WARN</b>。
     * 容忍的是"我们不关心的字段"，不是"格式错"：缺 {@code results}、类型不对仍然走失败路径。
     *
     * @param results 每条候选的下标与相关性分
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Response(List<Result> results) {
    }

    /**
     * @param index          对应输入 {@code documents} 中的下标
     * @param relevanceScore 0~1，同一请求内可比、跨请求不可比
     */
    @JsonIgnoreProperties(ignoreUnknown = true)
    record Result(int index, @JsonProperty("relevance_score") double relevanceScore) {
    }
}
