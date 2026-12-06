package io.github.claw4j.rag.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.Locale;

/**
 * 知识库的配置。
 *
 * <p>字段全部用包装类型：绑定对缺失的键只能传 null，原始类型会被填成 0，而这里的 0 都是坏值。
 *
 * <p>总开关是 {@code claw4j.rag.enabled}，读在 {@code RagAutoConfiguration} 的
 * {@code @ConditionalOnProperty} 上，record 里不再存一份。
 *
 * <p>默认关：建起一个知识库要一份文档目录与一次 embedding 调用，多数部署没有这两样。
 *
 * @param directory     文档目录。开着却没配它等于启动失败
 * @param topK          一次检索最终取回多少段
 * @param minSimilarity 相似度下限，只作用于向量那一路
 * @param chunkSize     一块最多多少 token（不是字符）
 * @param hybrid        混合检索（向量 + 全文两路）。关掉只剩向量
 * @param keyword       全文那一路的引擎与词项规则，引擎二选一
 * @param rerank        重排。关掉只影响顺序，不影响召回
 * @param parent        章节父块回填（small-to-big）。默认关
 * @param rewrite       检索前改写。默认关
 * @param answer        回答的范围约束。默认开
 */
@ConfigurationProperties("claw4j.rag")
public record RagProperties(String directory, Integer topK, Double minSimilarity, Integer chunkSize,
                            Hybrid hybrid, Keyword keyword, Rerank rerank, Parent parent, Rewrite rewrite,
                            Answer answer, Sync sync) {

    /**
     * 一次检索最终注入多少段，默认 10。
     *
     * <p>行业给的上下文宽度普遍是 10–20（Anthropic 的 Contextual Retrieval 实验里 top-20 的失败率
     * 低于 top-10）。改它会换尺子：Recall@k 随 k 单调不减，不同 k 的分数不能直接比。
     */
    public static final int DEFAULT_TOP_K = 10;

    /**
     * 相似度下限，默认 0.5。
     *
     * <p>出处：Microsoft Learn 给 OpenAI embeddings 的余弦距离区间 0.3（严格）到 0.6（宽松），
     * 换成相似度是 0.7 到 0.4，取中段并偏向召回一侧——后面还有重排与 {@code rerank.min-score}
     * 两道闸，在这里收太紧会丢掉本可以救回来的段落。
     *
     * <p>配 {@code 0} 是"这一路不筛"；越界在绑定期抛，不夹成默认值。
     */
    public static final double DEFAULT_MIN_SIMILARITY = 0.5;

    /**
     * 一块最多多少 token，默认 800。
     *
     * <p>单位是 token：同一个数字在字符口径下意味着块小一半。
     */
    public static final int DEFAULT_CHUNK_SIZE = 800;

    /**
     * 混合检索。
     *
     * @param enabled            关掉 = 只有向量那一路
     * @param candidatesPerRoute 每路各召回多少条，融合之后交给重排
     */
    public record Hybrid(Boolean enabled, Integer candidatesPerRoute) {

        /**
         * 每路 25 条。
         *
         * <p>融合按 id 去重，两路重叠很大，所以融合池约等于每路条数而不是两路之和：68 题量到每路 25
         * 融合后平均 24.6 条（关重排时），每路 15 只有 11.9 条。重排要看前 20 条，池子必须 ≥ 20，
         * 否则重排等于在十几条里排 10 条，筛选空间几乎为零。
         *
         * <p>不加到 30：重排只收 20 条，多出来的一直进不了重排，而按条数计费的是重排。
         */
        public static final int DEFAULT_CANDIDATES_PER_ROUTE = 25;

        public Hybrid {
            enabled = enabled == null || enabled;
            candidatesPerRoute = (candidatesPerRoute == null || candidatesPerRoute <= 0)
                    ? DEFAULT_CANDIDATES_PER_ROUTE : candidatesPerRoute;
        }

        static Hybrid defaults() {
            return new Hybrid(null, null);
        }
    }

    /**
     * 全文那一路：选哪个引擎，以及只属于 {@code substring} 引擎的那套词项规则。
     *
     * <p>分两层是因为 {@code engine=bm25} 时 {@code substring} 底下那八项一个字都不生效——分词、
     * IDF、长度归一都在引擎里。挂到 {@code substring} 下面之后，"这些值属于哪个引擎"由配置结构
     * 说出来，读的人不会以为切到 bm25 之后调 {@code max-anchors} 还有用。
     *
     * @param engine    用哪个引擎：{@code substring}（默认）或 {@code bm25}
     * @param substring 只对 {@code substring} 生效的词项规则
     */
    public record Keyword(String engine, Substring substring) {

        /**
         * 子串匹配引擎：{@code content ilike '%词项%'}，自己拆词项。任何 PG 都能跑，不要求额外扩展；
         * 它没有分词，"什么算词"只能靠 {@link Substring} 里那几条形状规则去猜。
         */
        public static final String ENGINE_SUBSTRING = "substring";

        /**
         * BM25 引擎：ParadeDB {@code pg_search} + jieba 分词 + IDF。要把数据库换成 ParadeDB 镜像，
         * 换过去之后 {@link Substring} 那八项全部不生效——{@code A1}、{@code A2} 这类两字符型号是
         * 它的默认行为，不需要形状规则。
         */
        public static final String ENGINE_BM25 = "bm25";

        public Keyword {
            engine = (engine == null || engine.isBlank())
                    ? ENGINE_SUBSTRING : engine.strip().toLowerCase(Locale.ROOT);
            // 拼错不回落：静默回落的表现是"改了配置没反应"，而这里两条路的代价差一个镜像。
            // 抛在绑定期，启动就看得见；换成运行期才发现，人只会以为"BM25 没效果"。
            if (!ENGINE_SUBSTRING.equals(engine) && !ENGINE_BM25.equals(engine)) {
                throw new IllegalArgumentException("claw4j.rag.keyword.engine 只能是 "
                        + ENGINE_SUBSTRING + " 或 " + ENGINE_BM25 + "，收到：" + engine);
            }
            substring = substring == null ? Substring.defaults() : substring;
        }

        static Keyword defaults() {
            return new Keyword(null, null);
        }

        /**
         * 是否走 BM25 引擎。只在这一处判断：装配选实现与建索引的任务都读它，散开写
         * {@code ENGINE_BM25.equals(...)} 会得到"装配走 BM25、索引按 substring 建"，
         * 表现是启动不报错、每次检索都失败。
         *
         * @return 配的是 BM25 时为 true
         */
        public boolean isBm25() {
            return ENGINE_BM25.equals(engine);
        }

        /**
         * {@code substring} 引擎的词项规则：一条查询怎么被拆成拿去 {@code ilike} 的子串。
         *
         * <p>这些值全都带领域假设，所以走配置而不是写死在代码里：锚点门槛躲不开型号的两位长度，
         * 整句的 12 字符在中文与英文里差一个量级，权重 3 对 1 是"字面精确 vs 覆盖度"的比值——
         * 换语言与语料就该重标。默认值就是配置化之前写死的那套，行为不变。
         *
         * @param anchorPattern     长锚点：以字母或数字开头、≥3 字符的连续 ASCII 片段
         * @param shortModelPattern 短型号：一个字母 + 1~2 位数字，两侧不接字母数字
         * @param cjkPattern        bigram 的切分范围：只在这些串内部两两切，不跨标点
         * @param maxAnchors        一条查询最多几个锚点（长短锚点共用这个名额）
         * @param maxTerms          一条查询最多几个词项；SQL 里每个词项是一个 {@code or} 加一个 {@code case}
         * @param wholeMaxChars     整句不超过多少字符才当词项
         * @param wholeWeight       整句与锚点的权重（锚点复用这个值）
         * @param bigramWeight      中文 bigram 的权重
         */
        public record Substring(String anchorPattern, String shortModelPattern, String cjkPattern,
                                Integer maxAnchors, Integer maxTerms, Integer wholeMaxChars,
                                Integer wholeWeight, Integer bigramWeight) {

            /** 长锚点。下限 3 是躲开 {@code a}、{@code 1} 这类噪声。 */
            public static final String DEFAULT_ANCHOR_PATTERN = "[A-Za-z0-9][A-Za-z0-9._-]{2,}";

            /**
             * 短型号。默认认"一个字母 + 1~2 位数字"，两侧不接字母数字。
             *
             * <p>单独一条是因为长锚点要求 ≥3 字符，而产品型号恰好两位：漏掉 {@code A2}，「A2 买一年延保
             * 多少钱」里就只剩"延保""一年"这些泛词，指不到整机价格表。两侧不接字母数字是为了不从
             * {@code SKU2024A2} 里切出 {@code 4A}。它按长相认，不按词表认。
             */
            public static final String DEFAULT_SHORT_MODEL_PATTERN =
                    "(?<![A-Za-z0-9])[A-Za-z]\\d{1,2}(?![A-Za-z0-9])";

            /** 连续汉字（含日文假名）。bigram 只在这类串内部切，跨标点拼出的组合文档里不存在。 */
            public static final String DEFAULT_CJK_PATTERN = "[\\u4e00-\\u9fff\\u3040-\\u30ff]+";

            /** 一条查询最多几个锚点。再多就是整句被切碎了：命中率上升，精度下降。 */
            public static final int DEFAULT_MAX_ANCHORS = 4;

            /** 一条查询最多几个词项。每个词项在 SQL 里是两个占位符，不封顶会拼出上千字符的语句。 */
            public static final int DEFAULT_MAX_TERMS = 12;

            /** 整句只在不超过这么多字符时当词项：长句加进去只是一条必然不命中的 {@code or}。 */
            public static final int DEFAULT_WHOLE_MAX_CHARS = 12;

            /** 整句与锚点的权重：命中一次就足以把它和"只沾了个虚词"的块分开。 */
            public static final int DEFAULT_WHOLE_WEIGHT = 3;

            /** bigram 的权重：它是覆盖度信号，单独命中一个不足以说明相关。 */
            public static final int DEFAULT_BIGRAM_WEIGHT = 1;

            public Substring {
                anchorPattern = (anchorPattern == null || anchorPattern.isBlank())
                        ? DEFAULT_ANCHOR_PATTERN : anchorPattern.strip();
                shortModelPattern = (shortModelPattern == null || shortModelPattern.isBlank())
                        ? DEFAULT_SHORT_MODEL_PATTERN : shortModelPattern.strip();
                cjkPattern = (cjkPattern == null || cjkPattern.isBlank())
                        ? DEFAULT_CJK_PATTERN : cjkPattern.strip();
                maxAnchors = (maxAnchors == null || maxAnchors <= 0) ? DEFAULT_MAX_ANCHORS : maxAnchors;
                maxTerms = (maxTerms == null || maxTerms <= 0) ? DEFAULT_MAX_TERMS : maxTerms;
                wholeMaxChars = (wholeMaxChars == null || wholeMaxChars <= 0)
                        ? DEFAULT_WHOLE_MAX_CHARS : wholeMaxChars;
                wholeWeight = (wholeWeight == null || wholeWeight <= 0) ? DEFAULT_WHOLE_WEIGHT : wholeWeight;
                bigramWeight = (bigramWeight == null || bigramWeight <= 0)
                        ? DEFAULT_BIGRAM_WEIGHT : bigramWeight;
            }

            /** 全部走默认值。检索器在没配这一节时用它。 */
            public static Substring defaults() {
                return new Substring(null, null, null, null, null, null, null, null);
            }
        }
    }

    /**
     * 重排。这是唯一一处直接调供应商 HTTP 的能力：框架没有 rerank 类型。
     *
     * @param enabled    默认开。关掉只损失排序质量，不损失召回
     * @param candidates 送进重排的条数；小于 topK 时按 topK 用
     * @param baseUrl    端点前缀。是 {@code compatible-api} 不是 {@code compatible-mode}，所以单独配一个
     * @param model      rerank 模型名
     * @param timeout    超时。超时按"候选原样返回"处理，不抛
     * @param apiKey     凭据句柄，默认复用 qwen 那把
     * @param minScore   重排分下限，默认见 {@link #DEFAULT_MIN_SCORE}；显式配 {@code 0} = 不剔
     * @param onFailure  重排服务失败时怎么办：{@code fail}（默认，这一轮失败）/ {@code fallback}
     */
    public record Rerank(Boolean enabled, Integer candidates, String baseUrl, String model, Duration timeout,
                         String apiKey, Double minScore, String onFailure) {

        /**
         * 端点失败就让这一轮失败。
         *
         * <p>重排一旦按 {@code min-score} 承担筛选，退回原顺序就等于该剔的没剔：端点正常时注入 3 段
         * 相关段落，抖动时注入 10 段、其中 7 段不相关，而回答仍然长得像模像样。
         */
        public static final String ON_FAILURE_FAIL = "fail";

        /**
         * 端点失败时退回原顺序、不写回、不剔。给"宁可排序差一点也要答"的部署：代价是同一个问题在
         * 端点正常与抖动时拿到不同质量的上下文，两边都不报错，所以它是显式选择，不是默认。
         */
        public static final String ON_FAILURE_FALLBACK = "fallback";

        /**
         * 默认 0.5：低于它的段落不进提示词。
         *
         * <p>默认要剔而不是 0：这个旋钮存在的理由是"不相关的段落不该占 top-k 名额"，默认 0 等于它
         * 不生效——政策题必然含语料词汇，全文那一路一定命中，于是一直注入几段沾边不相关的段落，
         * 模型照着念，"没有查到你问的那条"永远说不出口。
         *
         * <p>0.5 是行业值，不是我们量的：Cohere 在 Rerank 5 的发布说明里给出 BRIGHT / NanoBEIR /
         * ViDoRe V3 三个基准的默认阈值稳定在 0.47–0.53，取中点是唯一能对外交代的出处。
         * qwen3-rerank 没有公布跨域校准，换模型、换语言、换文档粒度都要用 68 题重量。
         */
        public static final double DEFAULT_MIN_SCORE = 0.5;

        /** 通义的 rerank 兼容端点（与 chat 的 {@code /compatible-mode/v1} 不同前缀）。 */
        public static final String DEFAULT_BASE_URL = "https://dashscope.aliyuncs.com/compatible-api/v1";

        /**
         * 默认模型。用 {@code qwen3-rerank} 而不是 {@code gte-rerank-v2}：后者官方宣布 2026-05-30
         * 下线，前者单请求支持 500 条文档（这里最多送 20 条）。
         */
        public static final String DEFAULT_MODEL = "qwen3-rerank";

        /**
         * 2 秒。重排挂在每轮对话的检索路径上，用户等的是首字；2 秒没回来就按原顺序走。
         * 这个值不该等于"模型多久能算完"。
         */
        public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(2);

        /**
         * 默认复用 qwen 那一家的句柄。重排端点与 qwen 的 chat 端点同一套凭据；写成独立配置而不是去读
         * {@code claw4j.model.providers}，本模块不依赖 agent 的模型路由表。
         */
        public static final String DEFAULT_API_KEY = "secret:qwen_api_key";

        /**
         * 默认 20 条送进重排。必须大于 {@code top-k}：相等时重排的输入条数等于最终条数，它就从
         * "筛选 + 排序"退化成"只排序"，而这件事在结果上看不出来。
         */
        public static final int DEFAULT_CANDIDATES = 20;

        public Rerank {
            enabled = enabled == null || enabled;
            candidates = (candidates == null || candidates <= 0) ? DEFAULT_CANDIDATES : candidates;
            baseUrl = (baseUrl == null || baseUrl.isBlank())
                    ? DEFAULT_BASE_URL : stripTrailingSlash(baseUrl.trim());
            model = (model == null || model.isBlank()) ? DEFAULT_MODEL : model.trim();
            timeout = (timeout == null || timeout.isZero() || timeout.isNegative())
                    ? DEFAULT_TIMEOUT : timeout;
            apiKey = (apiKey == null || apiKey.isBlank()) ? DEFAULT_API_KEY : apiKey.trim();
            minScore = minScore == null ? DEFAULT_MIN_SCORE : minScore;
            // 越界不夹逼：>1 会剔光每一段，症状与"文档没写"一模一样；夹成 1.0 只是把这个错误
            // 推迟到第一次提问。与 keyword.engine 同一条规矩——绑定期就抛，启动就看得见。
            if (minScore < 0 || minScore > 1) {
                throw new IllegalArgumentException(
                        "claw4j.rag.rerank.min-score 必须落在 [0,1]，收到：" + minScore);
            }
            onFailure = (onFailure == null || onFailure.isBlank())
                    ? ON_FAILURE_FAIL : onFailure.strip().toLowerCase(Locale.ROOT);
            // 拼错不回落：静默回落成 fail 的表现是"配了 fallback 却整轮失败"，而失败被当成了别的问题。
            if (!ON_FAILURE_FAIL.equals(onFailure) && !ON_FAILURE_FALLBACK.equals(onFailure)) {
                throw new IllegalArgumentException("claw4j.rag.rerank.on-failure 只能是 "
                        + ON_FAILURE_FAIL + " 或 " + ON_FAILURE_FALLBACK + "，收到：" + onFailure);
            }
        }

        /** 端点失败时是否让这一轮失败（默认是）。 */
        public boolean failFast() {
            return ON_FAILURE_FAIL.equals(onFailure);
        }

        static Rerank defaults() {
            return new Rerank(null, null, null, null, null, null, null, null);
        }

        /** 端点拼接只该有一处：{@code baseUrl + "/reranks"} 写两次就会有一次是双斜杠。 */
        public String rerankUrl() {
            return baseUrl + "/reranks";
        }

        private static String stripTrailingSlash(String url) {
            return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
        }
    }

    public RagProperties {
        directory = (directory == null || directory.isBlank()) ? null : directory.trim();
        topK = (topK == null || topK <= 0) ? DEFAULT_TOP_K : topK;
        minSimilarity = minSimilarity == null ? DEFAULT_MIN_SIMILARITY : minSimilarity;
        // 越界不夹逼：把 1.5 夹成 0.5，等于把"全挡"改成"几乎不挡"，方向正好相反。
        // 配 0 是"这一路不筛"的显式选择，所以下界含 0。
        if (minSimilarity < 0 || minSimilarity > 1) {
            throw new IllegalArgumentException(
                    "claw4j.rag.min-similarity 必须落在 [0,1]（0 = 这一路不筛），收到：" + minSimilarity);
        }
        chunkSize = (chunkSize == null || chunkSize <= 0) ? DEFAULT_CHUNK_SIZE : chunkSize;
        hybrid = hybrid == null ? Hybrid.defaults() : hybrid;
        keyword = keyword == null ? Keyword.defaults() : keyword;
        rerank = rerank == null ? Rerank.defaults() : rerank;
        parent = parent == null ? Parent.defaults() : parent;
        rewrite = rewrite == null ? Rewrite.defaults() : rewrite;
        answer = answer == null ? Answer.defaults() : answer;
        sync = sync == null ? Sync.defaults() : sync;
        // 两个阈值的关系单独校验：low-score-floor 判的是注入文档的最高分，而 min-score 已经把
        // 低于它的都剔了。前者不大于后者时，LOW_SCORE 这一档永远不可能出现——两个键各自都对，
        // 组合起来是死的。重排关掉时不校验：那时两者判的不是同一个分（融合分 vs 无）。
        if (rerank.enabled() && rerank.minScore() > 0 && answer.lowScoreFloor() != null
                && answer.lowScoreFloor() <= rerank.minScore()) {
            throw new IllegalArgumentException("claw4j.rag.answer.low-score-floor（"
                    + answer.lowScoreFloor() + "）必须大于 claw4j.rag.rerank.min-score（"
                    + rerank.minScore() + "），否则低分档永远不会触发；"
                    + "要关掉低分档就把 low-score-floor 配 0");
        }
    }

    /** 开了就必须有目录：没有目录的知识库检索永远返回空，而"空"与"没有这段"分不开。 */
    public boolean hasDirectory() {
        return directory != null;
    }

    /**
     * 章节父块回填（small-to-big）。
     *
     * <p>小块召回准、上下文碎：命中 350 字的一段，适用范围与例外都落在兄弟块里。打开后命中的子块
     * 会被同文档同章节的全部块拼成的父块替代。默认关：它用 token 换上下文完整度，收益要靠对照
     * 实验证明，而段数变少与 top-k 是两个方向，必须分开量。
     *
     * @param enabled  是否回填
     * @param maxChars 父块最多多少字符；超过就不聚合，保留原子块
     */
    public record Parent(Boolean enabled, Integer maxChars) {

        /** 2400 字符约等于 3 块（默认块长 800 token 上下），再大就该考虑摘要而不是拼接。 */
        public static final int DEFAULT_MAX_CHARS = 2400;

        public Parent {
            enabled = enabled != null && enabled;
            maxChars = (maxChars == null || maxChars <= 0) ? DEFAULT_MAX_CHARS : maxChars;
        }

        static Parent defaults() {
            return new Parent(null, null);
        }
    }

    /**
     * 检索前改写（{@code GuardedQueryRewriter} + 框架的 {@code RewriteQueryTransformer}）。
     *
     * <p>默认关：每轮多一次模型调用，收益只在"问题用词与文档完全不重叠"时出现。
     *
     * <p>两个正则都由部署方给，代码里没有词表：什么算"数值"、什么算"必须原样保留的标识"，
     * 售后合同、医疗指南、英文手册是三套答案。空 = 不做那一道检查。
     *
     * @param enabled     是否改写
     * @param timeout     等多久；超时按原问题检索
     * @param target      拼进提示词的目标检索系统描述，如「知识库」
     * @param prompt      自定义提示词；null 用内置中文模板，必须含 {@code {query}}
     * @param skipPattern 命中就跳过改写的正则；null = 从不跳过
     * @param keepPattern 改写结果必须原样保留的片段正则；null = 不做保留校验
     */
    public record Rewrite(Boolean enabled, Duration timeout, String target, String prompt,
                          String skipPattern, String keepPattern) {

        /**
         * 3 秒。改写挂在检索之前，用户等的是首字；1.5 秒对同步调用偏紧，实测命中率掉一半，
         * 那时改写等于随机生效，归因更难。
         */
        public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(3);

        /** 提示词里 {target} 的默认取值。它只影响改写方向，不影响检索。 */
        public static final String DEFAULT_TARGET = "知识库";

        public Rewrite {
            enabled = enabled != null && enabled;
            timeout = (timeout == null || timeout.isZero() || timeout.isNegative())
                    ? DEFAULT_TIMEOUT : timeout;
            target = (target == null || target.isBlank()) ? DEFAULT_TARGET : target.trim();
            prompt = (prompt == null || prompt.isBlank()) ? null : prompt;
        }

        static Rewrite defaults() {
            return new Rewrite(null, null, null, null, null, null);
        }
    }

    /**
     * 回答的范围约束：把检索到的资料交给模型时，限定"只答被问到的部分"。
     *
     * <p>问题不在"资料用不用"，在"用的时候用多少"：问"退货几天"，运费谁承担、生鲜例外也一并
     * 带上。行业里这一步通常靠长度代理（LangChain 的 rag-prompt 写 "three sentences maximum"），
     * 本模块不用句数：分级账期、例外清单这类合法答案会被截断。
     *
     * <p>默认开：关掉等于回到"多条信息请整合"，那是鼓励把多段都写进回答。
     *
     * @param enabled      是否用新的范围约束。关 = 回到旧三条，用于对照实验
     * @param instructions 自定义"用法"整段文本；null 用内置措辞。不能含花括号（&#123; / &#125;），
     *                     那会让 {@code {query}} 与 {@code {context}} 的渲染错位，所以启动时就拦
     */
    public record Answer(Boolean enabled, String instructions, Double lowScoreFloor) {

        /**
         * 低分线默认 0.6。
         *
         * <p>{@code rerank.min-score}（0.5）决定进不进提示词，这里决定"进了之后要不要留余地"：最高分
         * 落在 {@code [0.5, 0.6)} 时判 {@code KnowledgeHitKind.LOW_SCORE}，回答里对政策、价格、数字的
         * 断言要说明依据不足。出处是 Microsoft Learn 余弦区间 0.4–0.7 的上段。
         *
         * <p>必须大于 {@code rerank.min-score}，否则这一档永远不触发；配 {@code 0} 是显式关掉。
         */
        public static final double DEFAULT_LOW_SCORE_FLOOR = 0.6;

        public Answer {
            enabled = enabled == null || enabled;
            instructions = (instructions == null || instructions.isBlank()) ? null : instructions.strip();
            lowScoreFloor = lowScoreFloor == null ? DEFAULT_LOW_SCORE_FLOOR : lowScoreFloor;
            // 越界不夹逼：>1 会让每一轮都算低分，夹成 1.0 只是把这个错误藏起来。
            if (lowScoreFloor < 0 || lowScoreFloor > 1) {
                throw new IllegalArgumentException("claw4j.rag.answer.low-score-floor 必须落在 [0,1]"
                        + "（0 = 关掉低分档），收到：" + lowScoreFloor);
            }
            // 0 是"显式关掉"，存成 null：判档那边只认 null 表示不判，多一个"0 也算关"的判据
            // 就等于同一个开关有两处判断。
            if (lowScoreFloor == 0) {
                lowScoreFloor = null;
            }
        }

        /**
         * 全部走默认值：低分档按 {@link #DEFAULT_LOW_SCORE_FLOOR} 生效。
         *
         * <p>只留 canonical 这一个构造器：record 一旦有第二个，Spring Boot 的绑定就选不定该用哪个，
         * {@code low-score-floor} 会被整体忽略而启动不报错。
         */
        static Answer defaults() {
            return new Answer(null, null, null);
        }
    }

    /**
     * 送进重排的条数，不能少于最终要返回的条数，否则"重排之后取 topK"会取到候选之外。
     */
    public int rerankCandidates() {
        return Math.max(topK, rerank.candidates());
    }

    /**
     * 启动时的目录同步怎么跑。
     *
     * <p>同步是增量的（内容哈希 + 切块身份），日常重启只花 0.1 秒；真正慢的是"库空 / 切块身份
     * 变了 / 批量导入"，实测 111 份文档 177 秒。跑在启动线程上时，那 177 秒里进程对外是"还没
     * 起来"，滚动发布会因此被探针判成失败而反复重启，所以默认挪到后台；留 {@code blocking} 给
     * 测试与"宁可慢也要一次成功"的部署。
     *
     * @param mode        {@code background} 后台跑（默认）/ {@code blocking} 同步跑
     * @param onNotReady  未就绪时请求怎么办：{@code wait} 等一会儿（默认）/ {@code reject} 立刻 503
     * @param waitTimeout {@code wait} 最多等多久，默认 30 秒；等不到回 503 + Retry-After
     */
    public record Sync(String mode, String onNotReady, Duration waitTimeout) {

        /** 后台跑：启动不等它。 */
        public static final String BACKGROUND = "background";

        /** 同步跑：启动等它跑完，失败即启动失败（票 17 之前的唯一行为）。 */
        public static final String BLOCKING = "blocking";

        /** 未就绪时等一会儿。 */
        public static final String WAIT = "wait";

        /** 未就绪时立刻 503。 */
        public static final String REJECT = "reject";

        /**
         * 30 秒。冷启动要 177 秒，等满它不现实（连接会堆、客户端先超时）；而重启时索引基本没变，
         * 同步通常 1–2 秒就完，等待方感觉不到。
         */
        public static final Duration DEFAULT_WAIT_TIMEOUT = Duration.ofSeconds(30);

        public Sync {
            mode = BLOCKING.equalsIgnoreCase(mode) ? BLOCKING : BACKGROUND;
            onNotReady = REJECT.equalsIgnoreCase(onNotReady) ? REJECT : WAIT;
            waitTimeout = (waitTimeout == null || waitTimeout.isZero() || waitTimeout.isNegative())
                    ? DEFAULT_WAIT_TIMEOUT : waitTimeout;
        }

        public boolean isBackground() {
            return BACKGROUND.equals(mode);
        }

        public boolean isWait() {
            return WAIT.equals(onNotReady);
        }

        static Sync defaults() {
            return new Sync(null, null, null);
        }
    }

    /** 全部走默认值，但 {@code directory} 为空——这时 {@code hasDirectory()} 为 false。 */
    public static RagProperties defaults() {
        return new RagProperties(null, null, null, null, null, null, null, null, null, null, null);
    }
}
