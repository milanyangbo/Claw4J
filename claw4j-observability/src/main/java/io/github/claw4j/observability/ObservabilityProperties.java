package io.github.claw4j.observability;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.nio.charset.StandardCharsets;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.TreeSet;

/**
 * trace 导出的配置（P14）：通用的一个 OTLP HTTP 出口，加一组关于怎么导的旋钮，外加可选的 Langfuse 出口。
 *
 * <p>默认全关：{@link #enabled} 的默认值是 false。观测的成本不只是几条 span，而是一个连接池、一个
 * batch 线程、以及一条可能的跨网络出站——这三样都该由部署的人明确说「我要」。默认打开还会让「没配
 * 端点」变成本地的一堆重试。
 *
 * <p><b>两个出口是并列的，配了哪个用哪个</b>：{@link #endpoint} 是通用 OTLP（Jaeger / Collector），
 * {@link #langfuse} 是 Langfuse。两个都配就两条出口同时收，只配一个就只有一条，一个都不配连 provider
 * 都不建（见 {@code SinkConfiguredCondition}）。它们各有独立队列，一条挂掉不拖累另一条。
 *
 * <p>键名见 {@code application.yml} 的 {@code claw4j.observability} 段。
 *
 * @param enabled 总开关。关着时不建 provider、不建 exporter、不建线程
 * @param endpoint 通用 OTLP HTTP 的 base，例如 {@code http://localhost:4318}。带了 {@code /v1/traces}
 *     也认（不会拼成两遍）
 * @param serviceName resource 上的 {@code service.name}。后端按它分组，默认 {@code claw4j}
 * @param sampleRatio 采样比例，0..1。用 ParentBased(TraceIdRatioBased) 而不是裸 ratio，否则子 span
 *     可能被单独丢掉（见装配类里那段注释）
 * @param timeout 单次导出的超时。默认 10 秒：collector 不在同机时留出一次重试的余量
 * @param maxQueueSize batch 队列上限。满了会丢，丢的时候 OTel 自己打日志
 * @param serviceVersion resource 上的 {@code service.version}。为空时取本包的实现版本
 * @param environment resource 上的 {@code deployment.environment.name}（{@code prod} / {@code staging} /
 *     本机不填）。多环境共用一个后端时，没有它就分不出这条 trace 来自哪
 * @param captureContent 要不要把提示词、思维链、工具入参与返回写进 span。默认开——本项目的排障
 *     完全依赖它们；生产上它们是业务数据，部署方应当按合规要求关掉
 * @param langfuse Langfuse 出口。不给就是关，见 {@link Langfuse}
 * @param providerName 标准指标里 {@code gen_ai.provider.name} 的值。必填，且必须是标准枚举里的一个
 *     （{@code deepseek} / {@code openai} / {@code anthropic} …）
 * @param pricing 各模型的单价（{@code $/1M tokens}），用来算 {@code gen_ai.usage.cost}。填的是**标价**
 *     （高峰档），时段折扣见 {@link #pricingWindows}。空表示不算成本——宁可没有，也不写一个编出来的价
 * @param pricingWindows 折扣时段（ADR-0047）：命中哪个窗口，这一轮的单价就整体乘它的因子。空 = 不分时段
 * @param logsEndpoint OTel 事件（logs）的出口。空 = 不发：今天没有一个后端收 logs
 * @param quality 质量评估：1% 采样的相关性与忠实度判定，见 {@link Quality}
 * @param consoleSpans 要不要把每条 span 打到控制台。默认开——它是本机排障最省事的一条路：
 *     不用起 Jaeger、不用等批量导出，一轮对话下来直接在日志里看见谁慢、调了什么。
 */
@ConfigurationProperties("claw4j.observability")
public record ObservabilityProperties(Boolean enabled,
                                      String endpoint,
                                      String serviceName,
                                      Double sampleRatio,
                                      Duration timeout,
                                      Integer maxQueueSize,
                                      String serviceVersion,
                                      String environment,
                                      Boolean captureContent,
                                      Langfuse langfuse,
                                      String providerName,
                                      Map<String, ModelPrice> pricing,
                                      List<PricingWindow> pricingWindows,
                                      String logsEndpoint,
                                      Quality quality,
                                      Boolean consoleSpans) {

    /** 默认服务名。与项目同名：后端里一眼能认出这一堆 span 是谁的。 */
    public static final String DEFAULT_SERVICE_NAME = "claw4j";

    /** 默认 provider。项目当前接的是 DeepSeek，它也是标准枚举里的值（不是我们编的）。 */
    public static final String DEFAULT_PROVIDER_NAME = "deepseek";

    /** 默认全采：单机部署下量本来就小，采样是等量大了才该做的取舍。 */
    public static final double DEFAULT_SAMPLE_RATIO = 1.0;

    /** 默认 10 秒。OTLP 的批量导出是后台线程，卡住这一批不该卡住回答。 */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(10);

    /** 默认 2048。按每条 span 一两百字节算，满队列约是几百 KB。 */
    public static final int DEFAULT_MAX_QUEUE_SIZE = 2048;

    /** OTLP HTTP 的固定路径。自己拼而不依赖 exporter 的默认值：默认值随版本变，拼死在这里。 */
    private static final String TRACES_PATH = "/v1/traces";

    /** 事件的路径。与 traces 分开写死，理由同 {@link #TRACES_PATH}。 */
    private static final String LOGS_PATH = "/v1/logs";

    /**
     * 补齐缺省值，并把「配了个空串」与「没配」归一。
     *
     * <p>这一层不做校验抛错：配置写错（比如 ratio 写成 1.5）在启动时炸，比在第一次导出时静默按 0 采
     * 要清楚得多。但 ratio 夹到 [0,1] 就够了，它是连续量，越界的意图很明确。
     */
    public ObservabilityProperties {
        enabled = Boolean.TRUE.equals(enabled);
        endpoint = endpoint == null ? "" : endpoint.strip();
        serviceName = serviceName == null || serviceName.isBlank()
                ? DEFAULT_SERVICE_NAME : serviceName.strip();
        sampleRatio = sampleRatio == null ? DEFAULT_SAMPLE_RATIO
                : Math.max(0.0, Math.min(1.0, sampleRatio));
        timeout = timeout == null || timeout.isNegative() || timeout.isZero()
                ? DEFAULT_TIMEOUT : timeout;
        maxQueueSize = maxQueueSize == null || maxQueueSize < 1
                ? DEFAULT_MAX_QUEUE_SIZE : maxQueueSize;
        serviceVersion = serviceVersion == null ? "" : serviceVersion.strip();
        environment = environment == null ? "" : environment.strip();
        // 没写就是开：这一层是排障的眼睛，默认关掉的话第一次上生产就等于瞎了。
        captureContent = captureContent == null || captureContent;
        langfuse = langfuse == null ? Langfuse.disabled() : langfuse;
        providerName = providerName == null || providerName.isBlank()
                ? DEFAULT_PROVIDER_NAME : providerName.strip();
        pricing = pricing == null ? Map.of() : Map.copyOf(pricing);
        pricingWindows = pricingWindows == null ? List.of() : List.copyOf(pricingWindows);
        // 窗口里点名的模型必须在价格表里（ADR-0071）。拼错一个名字不会报错，只会让那一档永远不匹配，
        // 症状是"账单一倍"——没有人会想到配置。
        for (PricingWindow window : pricingWindows) {
            for (String model : window.models()) {
                if (!pricing.containsKey(model)) {
                    throw new IllegalStateException(
                            "pricing-windows 里窗口 " + window.label() + " 声明了模型 " + model
                                    + "，但 pricing 下没有它。拼错名字只会让这一档永远不生效，"
                                    + "不会报错。当前价格表：" + knownModels(pricing));
                }
            }
        }
        logsEndpoint = logsEndpoint == null ? "" : logsEndpoint.strip();
        quality = quality == null ? Quality.disabled() : quality;
        // 没写就是开：这一条是「本机排障能不能一眼看到 span」的开关，默认关掉的话，
        // 想看一眼还得先改配置重启。代价（每轮三十来行日志）写在 ADR-0054 的代价一节。
        consoleSpans = consoleSpans == null || consoleSpans;
    }

    /**
     * 一个都不配时的取值：关。
     *
     * @return 全默认配置
     */
    public static ObservabilityProperties defaults() {
        return new ObservabilityProperties(false, null, null, null, null, null, null, null, null, null,
                null, null, null, null, null, null);
    }

    /**
     * 这一次调用花了多少钱（USD）。
     *
     * <p><b>没配价就没有</b>：{@link OptionalDouble#empty()} 表示「这个模型的单价不知道」，调用方据此
     * **不写** {@code gen_ai.usage.cost}。不写 0，也不按别的模型的价估算——错的成本比没有成本更坏，
     * 后者一眼看得出缺，前者会被当成真的。
     *
     * <p>单价单位是 {@code $/1M tokens}，与各家定价页一致；这里除一次 1e6。
     *
     * @param model              模型名（与 {@code gen_ai.request.model} 同一个值）
     * @param inputTokens        输入 token 数，<b>含</b>命中缓存的那部分
     * @param cachedInputTokens  其中命中缓存的 token 数，可为 0
     * @param outputTokens       输出 token 数
     * @param at                 这一轮完成的时刻，用来查时段费率；为 null 时按标价
     * @return 成本；模型未配置单价时为空
     */
    public OptionalDouble costOf(String model, long inputTokens, long cachedInputTokens, long outputTokens,
                                 Instant at) {
        if (model == null || model.isBlank()) {
            return OptionalDouble.empty();
        }
        ModelPrice price = pricing.get(model);
        if (price == null) {
            return OptionalDouble.empty();
        }
        // 命中数是输入的子集。夹一下：厂商报来脏数（命中 > 输入）时不能靠负数把成本冲掉。
        long cached = Math.min(Math.max(cachedInputTokens, 0L), Math.max(inputTokens, 0L));
        double cacheReadPrice = price.cacheRead() == null ? price.input() : price.cacheRead();
        double cost = (inputTokens - cached) * price.input()
                + cached * cacheReadPrice
                + outputTokens * price.output();
        return OptionalDouble.of(cost * factorAt(model, at) / 1_000_000.0);
    }

    /**
     * 这个时刻该用哪个折扣因子（ADR-0047）。
     *
     * <p>按配置顺序取**第一个**命中的窗口；都不命中就是 1.0（标价）。一律按 UTC 判断：
     * 供应商的峰谷表本来就是 UTC 的，按服务器时区判断会在换机器时静默错两个小时。
     *
     * <p>先按模型筛、再比时段：不带 {@code models} 的窗口对所有模型生效，带了就只对名单里的生效。
     * 于是"一条规则覆盖所有模型"仍然是最省事的写法，只是不再是唯一写法。
     *
     * @param model 模型名；null 表示只认不带名单的窗口
     * @param at    时刻，可为 null（返回 1.0）
     * @return 折扣因子
     */
    public double factorAt(String model, Instant at) {
        if (at == null) {
            return 1.0;
        }
        for (PricingWindow window : pricingWindows) {
            if (window.covers(model, at)) {
                return window.factor();
            }
        }
        return 1.0;
    }

    /**
     * 价格表里的模型名，排序后拼成一句。报错时读的人要能一眼看出"我拼的是哪个、有的是哪些"；
     * 排序是为了同一条错配每次都打印同一句话，日志里能直接 grep。
     *
     * @param pricing 价格表
     * @return 可读的模型名列表
     */
    private static String knownModels(Map<String, ModelPrice> pricing) {
        return pricing.isEmpty() ? "（空）" : String.join("、", new TreeSet<>(pricing.keySet()));
    }

    /**
     * 通用出口真的会往外导吗。装配只看这一个判据：开着却配不出端点的组合在这里归到「不导」，
     * 而不是让 exporter 去连一个默认入口之后反复报连接失败。
     *
     * @return 开关打开且端点非空时为真
     */
    public boolean exporting() {
        return enabled && !endpoint.isEmpty();
    }

    /**
     * 至少有一个出口要导吗。装配用它决定「要不要建 provider」——只配了 Langfuse 而不配通用端点时，
     * provider 仍然要有，否则 Langfuse 那边一条都收不到。
     *
     * @return 任一出口可用时为真
     */
    public boolean exportingAny() {
        return exporting() || langfuse.exporting();
    }

    /**
     * 控制台算不算一个出口。
     *
     * <p>单独一个判据而不是并进 {@link #exportingAny()}：那个方法回答的是「有没有远端要收」，
     * 这个回答的是「本机要不要看」。混成一个的话，只开控制台的部署会被判成「一个出口都没有」，
     * provider 不建，连 traceId 都进不了 MDC。
     *
     * @return 观测开着且控制台出口没被关时为真
     */
    public boolean consoleExporting() {
        return enabled && Boolean.TRUE.equals(consoleSpans);
    }

    /**
     * 完整的上报地址。用户配 base（{@code http://host:4318}）是最常见的写法，直接配完整路径的人也不
     * 少——两种都认，避免拼成 {@code /v1/traces/v1/traces}。
     *
     * @return 带 {@code /v1/traces} 的地址；端点为空时是空串
     */
    public String tracesEndpoint() {
        if (endpoint.isEmpty()) {
            return "";
        }
        String base = stripTrailingSlash(endpoint);
        return base.endsWith(TRACES_PATH) ? base : base + TRACES_PATH;
    }

    private static String stripTrailingSlash(String value) {
        return value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
    }

    /**
     * OTel 事件的出口地址。**与 traces 分开配**：今天没有一个后端两样都收
     * （Jaeger 的 {@code /v1/logs} 是 404，langfuse-lite 是 501，Langfuse 官方只收 traces），
     * 合成一条会让「事件发不出去」看起来像「trace 也断了」。
     *
     * @return 带 {@code /v1/logs} 的地址；没配时是空串，这时一个事件都不发
     */
    public String logsEndpoint() {
        if (logsEndpoint.isEmpty()) {
            return "";
        }
        String base = stripTrailingSlash(logsEndpoint);
        return base.endsWith(LOGS_PATH) ? base : base + LOGS_PATH;
    }

    /**
     * 质量评估的开关与采样率。
     *
     * <p>默认关，且默认 1%。1% 是行业里 LLM-as-a-judge 在线采样的常见档位：判一次要多打一次模型，
     * 全量等于把成本翻倍，而 1% 已经足够看出「这周的答案变差没有」。
     *
     * @param enabled     开不开。关着时一次 judge 都不调
     * @param sampleRatio 采样率，0..1
     */
    public record Quality(Boolean enabled, Double sampleRatio) {

        /** 默认采样率。 */
        public static final double DEFAULT_SAMPLE_RATIO = 0.01;

        /** 归一：不开就是关，比率夹到 [0,1]。 */
        public Quality {
            enabled = Boolean.TRUE.equals(enabled);
            sampleRatio = sampleRatio == null ? DEFAULT_SAMPLE_RATIO
                    : Math.max(0.0, Math.min(1.0, sampleRatio));
        }

        /** 没配时的取值：关。 */
        public static Quality disabled() {
            return new Quality(false, null);
        }
    }

    /**
     * 一个模型的单价，单位 {@code $/1M tokens}（与各家定价页一致）。
     *
     * <p>不设默认价：不同供应商、不同时间的价都不一样，写死一个会被当成真的。部署方按自己的合同填。
     *
     * @param input  输入（prompt）每百万 token 的价格
     * @param output 输出（completion）每百万 token 的价格
     */
    /**
     * 一个模型的三档单价（{@code $/1M tokens}）：未命中、输出、命中缓存。
     *
     * <p>{@code cacheRead} 可以为空——那时命中部分按 {@code input} 算，也就是「不分档」，
     * 与没有这一档之前的行为一致。不设成「不知道」：模型这一条已经在价目表里了，
     * 只是没区分命中，这与「整个模型没配价」是两件事。
     *
     * @param input     未命中缓存的输入价
     * @param output    输出价
     * @param cacheRead 命中缓存的输入价，可为 null（按 {@code input} 算）
     */
    public record ModelPrice(Double input, Double output, Double cacheRead) {

        /** 负价没有意义；null 当 0，但整个模型没出现在 map 里时仍然是「不知道」。 */
        public ModelPrice {
            input = input == null ? 0.0 : Math.max(0.0, input);
            output = output == null ? 0.0 : Math.max(0.0, output);
            cacheRead = cacheRead == null ? null : Math.max(0.0, cacheRead);
        }
    }

    /**
     * 一个折扣时段（ADR-0047）：在这个窗口里，单价整体乘 {@code factor}。
     *
     * <p>为什么是因子而不是另写一套价：提供商的政策通常是「错峰一律半价」，一条规则覆盖所有模型；
     * 每个模型抄三档价，改价那天就会漏掉一个。
     *
     * <p>{@code models} 是后加的（ADR-0071）：那条假设不总成立——DeepSeek 有错峰价，通义的 embedding
     * 没有。不带名单的窗口对全部模型生效（与加这个字段之前完全一样）；带了名单就只对那些模型生效。
     * 名单里写了 {@code pricing} 里没有的模型名会在启动期失败：拼错一个名字不会报错、只会让那一档
     * 永远不匹配，症状是"账单一倍"，而没人会想到配置。
     *
     * @param label  名字，只用来让人读懂（{@code off-peak}）
     * @param factor 因子，{@code 0.5} 表示半价；null 当 1.0
     * @param utc    命中的时间段（UTC）；空表示永不命中
     * @param models 只对哪些模型生效；空表示全部
     */
    public record PricingWindow(String label, Double factor, List<UtcRange> utc, List<String> models) {

        public PricingWindow {
            label = label == null || label.isBlank() ? "unnamed" : label.strip();
            factor = factor == null ? 1.0 : Math.max(0.0, factor);
            utc = utc == null ? List.of() : List.copyOf(utc);
            models = models == null ? List.of() : models.stream()
                    .filter(name -> name != null && !name.isBlank())
                    .map(String::strip)
                    .toList();
        }

        /**
         * 这个时刻、这个模型，命中这个窗口吗。
         *
         * @param model 模型名；为 null 时只有不带名单的窗口命中
         * @param at    时刻
         * @return 命中为真
         */
        boolean covers(String model, Instant at) {
            if (!models.isEmpty() && (model == null || !models.contains(model))) {
                return false;
            }
            return covers(at);
        }

        /**
         * 这个时刻在其一时段里吗（不看模型）。
         *
         * @param at 时刻
         * @return 命中为真
         */
        boolean covers(Instant at) {
            ZonedDateTime inUtc = at.atZone(ZoneOffset.UTC);
            DayOfWeek day = inUtc.getDayOfWeek();
            LocalTime time = inUtc.toLocalTime();
            return utc.stream().anyMatch(range -> range.covers(day, time));
        }

        /**
         * 一周里的一个时间段。
         *
         * @param days 生效的星期几；空表示每天
         * @param from 起点（含），null 当 00:00
         * @param to   终点（不含），null 表示到当天结束
         */
        public record UtcRange(List<DayOfWeek> days, LocalTime from, LocalTime to) {

            public UtcRange {
                days = days == null || days.isEmpty() ? List.of(DayOfWeek.values()) : List.copyOf(days);
                from = from == null ? LocalTime.MIDNIGHT : from;
                if (to != null && !to.isAfter(from)) {
                    // 跨午夜的窗口写成一段必然是笔误：拆成两段语义清楚，隐式推断会让人算错边界。
                    throw new IllegalArgumentException(
                            "时段 " + from + "–" + to + " 的终点不在起点之后；跨午夜请拆成两段");
                }
            }

            boolean covers(DayOfWeek day, LocalTime time) {
                if (!days.contains(day) || time.isBefore(from)) {
                    return false;
                }
                return to == null || time.isBefore(to);
            }
        }
    }

    /**
     * Langfuse 出口。
     *
     * <p>和通用出口不共用 {@link #tracesEndpoint()}：Langfuse 的摄取路径是
     * {@code /api/public/otel/v1/traces}，不是 {@code /v1/traces}。当初想复用那一段，结果会打到
     * {@code http://localhost:3000/v1/traces} 上——404，而且 exporter 只记一条「导出失败」，
     * 看起来像 Langfuse 没起来。两种路径分开写死在各自的地方。
     *
     * @param enabled 这一条出口开不开
     * @param endpoint Langfuse 的基地址，例如 {@code http://localhost:3000}（自托管）或
     *     {@code https://cloud.langfuse.com}。写全的
     *     {@code …/api/public/otel/v1/traces} 也认
     * @param publicKey 项目公钥（{@code pk-lf-…}）。真 Langfuse 缺它必然 401
     * @param secretKey 项目私钥（{@code sk-lf-…}）
     */
    public record Langfuse(Boolean enabled, String endpoint, String publicKey, String secretKey) {

        /** 自托管的默认地址。langfuse-lite 也在这个端口上。 */
        public static final String DEFAULT_ENDPOINT = "http://localhost:3000";

        /** Langfuse 的 OTLP 摄取前缀。与通用出口的 {@code /v1/traces} 不是一回事。 */
        private static final String OTLP_BASE_PATH = "/api/public/otel";

        /** 信号专用路径。base 上拼它，拼完才是完整地址。 */
        private static final String TRACES_PATH = "/v1/traces";

        /**
         * 归一：空串与没配一样。
         *
         * <p>端点没写就给默认值，但**不会**因此变成「要导」——{@link #exporting()} 还要看开关和两个
         * key。给默认值只是为了让错误信息里能写出「它本来会去哪儿」，比写一个空串有用。
         */
        public Langfuse {
            enabled = Boolean.TRUE.equals(enabled);
            endpoint = endpoint == null || endpoint.isBlank()
                    ? DEFAULT_ENDPOINT : endpoint.strip();
            publicKey = publicKey == null ? "" : publicKey.strip();
            secretKey = secretKey == null ? "" : secretKey.strip();
        }

        /**
         * 没配这一条出口时的取值。
         *
         * @return 关着的 Langfuse 配置
         */
        public static Langfuse disabled() {
            return new Langfuse(false, null, null, null);
        }

        /**
         * 这一条出口真的能导吗：开关开、且两个 key 都在。
         *
         * <p>key 缺一个就不导，而不是照发：真 Langfuse 会回 401，而 exporter 的失败只留一条日志。
         * 「以为接上了、其实一条没到」是这一层最坏的失败姿势，所以宁可在装配时就把话说清楚。
         *
         * @return 开关开且两个 key 都非空时为真
         */
        public boolean exporting() {
            return enabled && !publicKey.isEmpty() && !secretKey.isEmpty();
        }

        /**
         * 缺了哪一项。装配打日志时点名用——只说「没配好」等于让人自己翻四个配置项。
         *
         * @return 缺的配置项，逗号分隔；都齐时是空串
         */
        public String missing() {
            if (!enabled) {
                return "enabled";
            }
            StringBuilder missing = new StringBuilder();
            if (publicKey.isEmpty()) {
                missing.append(missing.isEmpty() ? "" : "、").append("public-key");
            }
            if (secretKey.isEmpty()) {
                missing.append(missing.isEmpty() ? "" : "、").append("secret-key");
            }
            return missing.toString();
        }

        /**
         * 完整的摄取地址：base + {@code /api/public/otel/v1/traces}。
         *
         * <p>三种写法都认：只给 host、给到 {@code /api/public/otel}、给到 {@code /v1/traces}。
         * 已带的不重复拼——拼成 {@code …/v1/traces/v1/traces} 的结果是 404，且只在失败日志里出现。
         *
         * @return 带 {@code /v1/traces} 的地址
         */
        public String tracesEndpoint() {
            String base = endpoint.endsWith("/") ? endpoint.substring(0, endpoint.length() - 1) : endpoint;
            if (base.endsWith(TRACES_PATH)) {
                return base;
            }
            return base.endsWith(OTLP_BASE_PATH)
                    ? base + TRACES_PATH
                    : base + OTLP_BASE_PATH + TRACES_PATH;
        }

        /**
         * 认证头的值：{@code Basic base64(publicKey:secretKey)}。
         *
         * <p>Langfuse 只认 Basic，不认 Bearer。用 {@link StandardCharsets#UTF_8} 显式编码：默认字符集
         * 在容器里可能是别的，而 key 是 ASCII，坏掉时表现为莫名其妙的 401。
         *
         * @return {@code Authorization} 头的值
         */
        public String authorization() {
            String pair = publicKey + ":" + secretKey;
            return "Basic " + Base64.getEncoder()
                    .encodeToString(pair.getBytes(StandardCharsets.UTF_8));
        }
    }
}
