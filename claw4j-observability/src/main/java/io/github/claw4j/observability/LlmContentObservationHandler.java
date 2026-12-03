package io.github.claw4j.observability;

import io.github.claw4j.domain.ContextKeys;
import io.github.claw4j.domain.port.PromptArchive;
import io.github.claw4j.domain.principal.Principal;
import io.github.claw4j.model.observation.ModelReasoning;
import io.github.claw4j.model.usage.CacheUsage;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationView;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.tracing.BaggageInScope;
import io.micrometer.tracing.Span;
import io.micrometer.tracing.Tracer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.observation.ChatClientObservationContext;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.embedding.EmbeddingResponse;
import org.springframework.ai.embedding.EmbeddingResponseMetadata;
import org.springframework.ai.embedding.observation.EmbeddingModelObservationContext;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.OptionalDouble;
import java.util.TreeSet;
import java.util.function.Supplier;

/**
 * 把「这一轮问了什么、发给模型的是什么、模型想了什么、工具收到了什么」挂到 span 上，并记 token 用量。
 *
 * <p>为什么还要这一层：bridge 那个 handler 只负责开/关 span 与打标签（模型名、token 那些
 * {@code gen_ai.*}），**它不记内容**——语义约定里没有「prompt 全文」这一项。而排查「为什么没检索
 * 工具」要的恰恰是内容：用户原话、拼完之后的完整提示词、模型的思维链。这三样只有拿得到
 * {@code Observation.Context} 的这一层能取。
 *
 * <p><b>为什么写在 {@code onScopeOpened} 而不是 {@code onStart}</b>：bridge 那个 handler 在
 * {@code onStart} 里建 span，但要到 {@code onScopeOpened} 才把它设成「当前 span」。在 {@code onStart}
 * 里读 {@code tracer.currentSpan()} 拿到的是**父** span——症状是工具入参挂到了 advisor 上、提示词挂到了
 * {@code call} 上，而且不报错，看起来像属性丢了一半。原长度、入参、原话都放这里；
 * 返回与思维链要等 {@code onStop}（那时才有结果），用的仍是这里存下的那段 span。
 *
 * <p>内容（提示词、思维链、工具入参与返回）受 {@code claw4j.observability.capture-content} 控制：
 * 默认开，生产上它们算业务数据，可以关。关掉之后**结构全在、只有内容是空的**——判据仍然成立。
 *
 * <p><b>Langfuse 那一半（票 09）</b>：Langfuse 不认我们的 {@code claw4j.*} 键，它认自己的一套
 * （{@code langfuse.observation.type} / {@code .input} / {@code .output} / {@code langfuse.session.id} /
 * {@code langfuse.user.id}）。开了 Langfuse 出口时这里就地再写一份，值与 {@code claw4j.*} 同源。
 * 为什么写在同一个 handler 里而不是再挂一个：两套键必须同时出现在**同一段 span** 上，分成两个 handler
 * 后寄存器顺序一变就会漂（顺序错了的表现是 Langfuse 那边 input 为空，不报错）。
 */
public final class LlmContentObservationHandler implements ObservationHandler<Observation.Context> {

    /** 单个属性的上限。超了截断并注明原长度。 */
    private static final int MAX_CHARS = 4000;

    /**
     * 超长时保留的**头**与**尾**。
     *
     * <p>只留头是个坑：RAG 片段与历史都排在提问之前，一超上限，被切掉的恰好是「这次问了什么」。
     * 所以头留一段（人设、口径、工具清单在那儿），尾留一大段（注入的资料 + 这一问）。
     */
    private static final int HEAD_CHARS = 1200;

    /** 见 {@link #HEAD_CHARS}。 */
    private static final int TAIL_CHARS = 2600;

    /** 把 scope 打开时那段 span 存下来：onStop 时它已经不在 scope 上了。 */
    private static final String SPAN_KEY = LlmContentObservationHandler.class.getName() + ".span";

    /** 用户原话挂这个键。 */
    static final String ATTR_QUERY = "claw4j.query";

    /** 拼完之后真正发给模型的那份。 */
    static final String ATTR_PROMPT = "claw4j.prompt";

    /** 模型的思维链（DeepSeek 的 reasoning_content）。没有就是没有，不补空串。 */
    static final String ATTR_REASONING = "claw4j.reasoning";

    /** 这一轮真正发给模型的提示词有几条消息、共多少字符（截断前的真实长度）。 */
    static final String ATTR_PROMPT_MESSAGES = "claw4j.prompt.messages";

    /** 其中属于上下文的条数（不算 system 与最后那条 user）——这就是「带了几条历史」。 */
    static final String ATTR_PROMPT_HISTORY = "claw4j.prompt.history_messages";

    /** 提示词总字符数（截断前的真实值）。凭它判断截断有没有发生。 */
    static final String ATTR_PROMPT_CHARS = "claw4j.prompt.chars";

    /**
     * 整份提示词的摘要（SHA-256 前 16 位十六进制）。
     *
     * <p>它不是内容，是"两次输入是不是同一份"的判据：同一轮问题昨天与今天的答案不同，
     * 先看这两个哈希——一样，说明是模型或参数变了；不一样，说明上下文变了（历史、检索、人设）。
     *
     * <p><b>不看 {@code capture-content}</b>：内容捕获关掉之后，这是唯一还能回答"输入一样吗"的东西。
     */
    static final String ATTR_PROMPT_SHA256 = "claw4j.prompt.sha256";

    /**
     * 这一轮发给模型的工具清单摘要。
     *
     * <p>工具来自配置与插件，不受 {@code service.version} 覆盖：同一份 jar 换个部署，
     * 工具可能多两个少两个，答案就会变，而代码上看不出来。
     */
    static final String ATTR_TOOLS_DIGEST = "claw4j.tools.digest";

    /** 工具这次收到的参数（JSON 原文，截断）。 */
    static final String ATTR_TOOL_ARGUMENTS = "claw4j.tool.arguments";

    /** 工具这次返回的内容（截断）。空返回就是空串——那是证据，不要省。 */
    static final String ATTR_TOOL_RESULT = "claw4j.tool.result";

    /** 工具这一档的结果：{@code ok} / {@code error}。与指标那个 outcome 标签同名同值。 */
    static final String ATTR_TOOL_OUTCOME = "claw4j.tool.outcome";

    /** 失败类型：异常类名。只回答「哪一类错」，不替代审计里的错误码。 */
    static final String ATTR_ERROR_TYPE = "error.type";

    /** 谁在问。用假名（{@code Principal.userId}），不是真实身份。 */
    static final String ATTR_USER = "claw4j.user";

    /**
     * 这个部署的人设指纹（8 位）。答"当时跑的是哪一版人设"，跨天不变。
     *
     * <p>与 {@link #ATTR_PROMPT_SHA256} 分工：那个是整份提示词（带历史与检索结果），每轮都变；
     * 这个只由人设、共享段与口径决定。答案变差时先看这一格有没有变——变了，先怀疑提示词，
     * 而不是模型或参数。
     */
    static final String ATTR_PERSONA_HASH = ContextKeys.PERSONA_HASH;

    /**
     * 这一轮的编号。它原来是自建 {@code execution} span 上的属性（那层 span 删掉了），
     * 现在挂在最外层的应用 span（{@code spring_ai chat_client}）上——按它去 {@code audit_event}
     * 表里查，一次运行的每条事件都在。trace 与审计之间只有这一个键。
     */
    static final String ATTR_EXECUTION_ID = "claw4j.execution.id";

    /**
     * 工具失败时由 {@code MeteredToolCallback} 写进 observation context 的键。
     *
     * <p>为什么绕这一下：工具的异常被框架的 {@code ToolExecutionExceptionProcessor} 吞成一条工具结果，
     * 观察本身**不会出错**，span 于是显示 OK（实测过）。失败只发生在这条回调里，只有它知道，
     * 所以由它记一笔、由这里在 span 结束前读出来。
     *
     * <p><b>2026-12-01 起是 public</b>（ADR-0056）：写这一笔的 {@code MeteredToolCallback} 留在
     * `claw4j-agent`（它同时写审计），读它的 handler 搬到了本模块，两边不再同一个包。
     * 它因此是一条**跨模块的契约**：改这个键的名字，两个模块一起改，否则失败会静默变成 OK。
     */
    public static final String CONTEXT_TOOL_FAILURE = LlmContentObservationHandler.class.getName() + ".toolFailure";

    // ---- 指标（票 13）：名字、单位、桶全按 OTel GenAI 语义约定 ----
    //
    // 为什么不用 gen_ai.client.token.usage 那个旧名：标准已经从它迁到
    // `gen_ai.client.inference.usage.*`（Counter）与 `gen_ai.client.inference.operation.*`（Histogram），
    // 旧名在新文档里不再出现。自己编一套的代价是：现成的看板、告警模板、Collector 处理器都不认。

    /** 输入 token 用量：标准 Counter，单位 {@code {token}}。 */
    private static final String METRIC_INPUT_TOKENS = "gen_ai.client.inference.usage.input_tokens";

    /** 输出 token 用量：标准 Counter，单位 {@code {token}}。 */
    private static final String METRIC_OUTPUT_TOKENS = "gen_ai.client.inference.usage.output_tokens";

    /** 单次调用的输入 token 分布：标准 Histogram，单位 {@code {token}}。 */
    private static final String METRIC_INPUT_TOKENS_DIST = "gen_ai.client.inference.operation.input_tokens";

    /**
     * 缓存命中的输入 token：标准 Counter，单位 {@code {token}}。
     *
     * <p>它是 input 的子集，标准原话是 input "including cached tokens"——所以这里多发一份，
     * 不从 input 里减掉。看板要「命中率」时用这一条除 input，而不是拿两者相加。
     */
    private static final String METRIC_CACHE_READ_TOKENS =
            "gen_ai.client.inference.usage.cache_read.input_tokens";

    /** 写入供应商缓存的输入 token：标准 Counter，单位 {@code {token}}。只有部分厂商有。 */
    private static final String METRIC_CACHE_WRITE_TOKENS =
            "gen_ai.client.inference.usage.cache_write.input_tokens";

    /** 单次调用的输出 token 分布：标准 Histogram，单位 {@code {token}}。 */
    private static final String METRIC_OUTPUT_TOKENS_DIST = "gen_ai.client.inference.operation.output_tokens";

    /** 推理时长：标准 Histogram，单位 {@code s}。Spring AI 的 {@code gen_ai.client.operation} 不是标准名。 */
    private static final String METRIC_INFERENCE_DURATION = "gen_ai.client.inference.duration";

    /**
     * 这一轮花了多少钱：Counter，单位 {@code USD}。
     *
     * <p><b>这不是 OTel 标准</b>：标准把成本划在应用层，GenAI 语义约定里没有 cost 这一条。名字借的是
     * Langfuse 的 span 属性（同名同值），这样 trace 与 metrics 一个词通吃，不必解释"这两个是同一件事"。
     * 写成 {@code gen_ai.client.inference.usage.cost} 才是错的——那个前缀是标准的命名空间，编一条
     * 进去会被当成"标准里有这么一条"。
     *
     * <p>单位写 {@code USD} 而不写 {@code {USD}}：Prometheus 侧实测 {@code {token}} 会渲染成
     * {@code __token__}（{@code gen_ai_client_inference_usage_input_tokens__token__total}），
     * Micrometer 不认 UCUM 的注解单位，写方括号只会得到一串下划线。
     */
    private static final String METRIC_COST = "gen_ai.usage.cost";

    /**
     * 嵌入的时长与输入 token：标准各给了专属名（ADR-0071）。
     *
     * <p>标准明确把 {@code gen_ai.client.operation.duration} 划出 embeddings 之外，不能复用 chat 那两条
     * 指标名——复用会让人以为"embedding 也走 inference"，而两边的量级、单价、调用频率完全不同。
     *
     * <p>这两条**都只有 Histogram，没有 Counter**：标准只定义了 operation 直方图。总量靠 {@code _sum}，
     * 不另造一个 Counter 再自称标准。
     */
    private static final String METRIC_EMBEDDING_DURATION = "gen_ai.client.embeddings.duration";

    private static final String METRIC_EMBEDDING_INPUT_TOKENS =
            "gen_ai.client.embeddings.operation.input_tokens";

    /** 标准给的 token 分布桶。 */
    private static final double[] TOKEN_BUCKETS = {
            1, 4, 16, 64, 256, 1024, 4096, 16384, 65536, 262144, 1048576, 4194304, 16777216, 67108864
    };

    /** 标准给的时长桶（秒）。用 double 而不是 Duration：Micrometer 的 Timer 单位固定为 seconds，
     *  改成 DistributionSummary 才能把 baseUnit 写成标准要求的 {@code s}。 */
    private static final double[] DURATION_BUCKETS = {
            0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10, 30, 60
    };

    /**
     * 标准要求必填的 operation 名。这一层处理两种：chat 与嵌入。
     *
     * <p>它是标签、不是指标名的前缀——两者的指标名各自独立，见 {@link #METRIC_EMBEDDING_DURATION}。
     */
    private static final String OPERATION_CHAT = "chat";

    /** 嵌入操作的 operation 名。标准枚举里的值，不是我们编的。 */
    private static final String OPERATION_EMBEDDINGS = "embeddings";

    /** 这一轮开始的纳秒时间。{@code Observation.Context} 自己没有 start/stop，只能自己记。 */
    private static final String START_NANOS_KEY = LlmContentObservationHandler.class.getName() + ".startNanos";

    /** Langfuse 的成本属性。OTel 标准没有 cost（价格不是技术事实），这是 Langfuse 的映射。 */
    private static final String LF_COST = "gen_ai.usage.cost";

    // ---- Langfuse（票 09）----
    //
    // 这一组键与上面 claw4j.* 的值同源、名字不同。Langfuse 只认它自己这套：不写的话 generation 的
    // input/output 是 null，而 trace 级的 input/output 取自**根 observation**——根上没有就是空。

    /** Langfuse 的 observation 类型。显式类型优先级最高，值只能是它那十来个之一。 */
    static final String LF_TYPE = "langfuse.observation.type";

    /** Langfuse 的 observation 输入。generation 上是提示词，tool 上是入参，根上是用户原话。 */
    static final String LF_INPUT = "langfuse.observation.input";

    /** Langfuse 的 observation 输出。 */
    static final String LF_OUTPUT = "langfuse.observation.output";

    /**
     * 首块到达的时刻。Langfuse 用它算 TTFT（流式）。
     *
     * <p>OTel 标准里没有这个属性——标准只有 {@code gen_ai.client.inference.time_to_first_chunk}
     * 这个**指标**。所以这是 Langfuse 的映射，不是标准，别拿标准去核它。
     */
    static final String LF_COMPLETION_START = "langfuse.observation.completion_start_time";

    /** 会话键。Langfuse 按它把多轮问答串成一条 session；用的是 OTel 标准名，不是它的私有键。 */
    static final String ATTR_SESSION = SessionBaggageSpanProcessor.SESSION_ID;

    /** 用户。用假名，与 {@link #ATTR_USER} 同一个值；同样是 OTel 标准名。 */
    static final String ATTR_USER_ID = SessionBaggageSpanProcessor.USER_ID;

    /**
     * 根 span 的引用，在 {@code onStart} 里存下来的那一段。
     *
     * <p>为什么需要它：Langfuse v4 的 trace 级 input/output 只从**根 observation** 读，而我们的根是
     * Boot 的 {@code http post /api/chat}，不是 {@code spring_ai chat_client}。在 {@code onStart} 里
     * {@code tracer.currentSpan()} 拿到的恰好是父（＝根）——这个时序在本类的类注释里写过（它当初是个坑），
     * 这里正面用它。父 span 一定晚于子 span 结束，所以 {@code onStop} 时往上写是安全的。
     */
    private static final String ROOT_SPAN_KEY = LlmContentObservationHandler.class.getName() + ".rootSpan";

    /**
     * 这一轮放进去的 baggage scope，{@code onScopeClosed} 时关掉。
     *
     * <p>不关的代价不是「属性多一点」：baggage 是放在线程上下文里的，回复完不还原，这个线程下一个
     * 请求会继承上一个人的会话与用户——串号，而且查不出来。
     */
    private static final String BAGGAGE_SCOPE_KEY = LlmContentObservationHandler.class.getName() + ".baggageScope";

    /**
     * 这一轮的编号，挂在 observation context 上，供 {@code onStop} 找首块时间。
     *
     * <p>ChatClient 那一层从请求上下文里直接取；ChatModel 那一层取不到（它的 request 是 Prompt，
     * 没有 context map），只能靠父 span 的 spanId 从 {@link #executionByClientSpan} 反查。
     */
    static final String EXECUTION_KEY = LlmContentObservationHandler.class.getName() + ".executionId";

    private static final Logger log = LoggerFactory.getLogger(LlmContentObservationHandler.class);

    private final Tracer tracer;

    /** 指标注册表。没给时为 null——那就只上 span，不记指标。 */
    private final MeterRegistry meters;

    /** 要不要把内容写进 span。 */
    private final boolean captureContent;

    /** 要不要额外写一份 {@code langfuse.*}。只在 Langfuse 出口真的会导时为真。 */
    private final boolean langfuse;

    /** 配置：模型单价（算成本）与 provider 名（标准指标必填标签）。 */
    private final ObservabilityProperties properties;

    /**
     * 整份提示词的存档口。<b>按需取</b>：返回 null 表示这个部署没开存档。
     *
     * <p>为什么是 {@code Supplier} 而不是直接注入 bean：这一层在容器刷新的早期就被装上了
     * （{@code BeanPostProcessor}），那时去取一个依赖 {@code JdbcTemplate} 的 bean，会把
     * 数据源连同迁移一起提前拉起来。改成调用时取——那是第一次调模型的时候，早已就绪。
     */
    private final Supplier<PromptArchive> archive;

    /**
     * @param tracer         桥接出来的 tracer
     * @param meters         指标注册表，可为 null
     * @param captureContent 是否记录提示词 / 思维链 / 工具内容
     * @param langfuse       是否额外写 {@code langfuse.*} 那一套键
     * @param properties     配置（模型单价、provider 名）
     * @param archive        存档口的取值方式，没开时它的 {@code get()} 返回 null
     */
    public LlmContentObservationHandler(Tracer tracer, MeterRegistry meters, boolean captureContent,
                                        boolean langfuse, ObservabilityProperties properties,
                                        Supplier<PromptArchive> archive) {
        this.tracer = tracer;
        this.meters = meters;
        this.captureContent = captureContent;
        this.langfuse = langfuse;
        this.properties = properties;
        this.archive = archive;
    }

    /**
     * 记下这一轮的根 span。
     *
     * <p>只做这一件事：{@code onStart} 时 scope 还没开，{@code currentSpan()} 是父（根）；到了
     * {@code onScopeOpened} 就换成自己了，那时再找父 span 没有 API 可用。
     *
     * <p>不看 Langfuse 开关：会话与用户是标准属性，Jaeger 那边也要（票 10）。
     *
     * @param context 刚要开始的观察上下文
     */
    @Override
    public void onStart(Observation.Context context) {
        // 标准指标 gen_ai.client.inference.duration 要用真实耗时，而 Context 自己不带起止时间。
        if (context instanceof EmbeddingModelObservationContext) {
            // 嵌入那边只借这一格：时长同样要真实值，其余（内容、执行编号）与它无关。
            context.put(START_NANOS_KEY, System.nanoTime());
        }
        if (context instanceof ChatModelObservationContext) {
            context.put(START_NANOS_KEY, System.nanoTime());
            // 这一层是 generation，首块时间要写到它身上；而首块只有 ChatClientAgentPort 看得见。
            // onStart 时 currentSpan() 还是父（chat_client）——这个时序在票 09 踩过，这里正面用。
            String executionId = executionIdOf(context);
            if (executionId != null) {
                context.put(EXECUTION_KEY, executionId);
            }
        }
        if (!(context instanceof ChatClientObservationContext)) {
            return;
        }
        Span root = tracer.currentSpan();
        if (root != null) {
            context.put(ROOT_SPAN_KEY, root);
        }
    }

    @Override
    public void onScopeOpened(Observation.Context context) {
        Span span = tracer.currentSpan();
        if (span == null) {
            return;
        }
        context.put(SPAN_KEY, span);
        if (context instanceof ChatClientObservationContext client) {
            String query = userTextOf(client.getRequest().prompt());
            // 这一层在最外面，request 里是用户原话（还没被 advisor 改写）。
            span.tag(ATTR_QUERY, truncate(query));
            // 编号由 PromptComposer 用 spec.param 塞进请求上下文，这里取回来落到根上。
            Object executionId = client.getRequest().context().get(ContextKeys.EXECUTION_ID);
            if (executionId instanceof String id && !id.isBlank()) {
                span.tag(ATTR_EXECUTION_ID, id);
                // 两处都记：context 给这一层 onStop 收尾用，spanId 索引给下面 ChatModel 那一层查。
                // 这一层 onStop 收尾时要清首块时间，所以自己也留一份。
                context.put(EXECUTION_KEY, id);
            }
            Object principal = client.getRequest().context().get(ContextKeys.PRINCIPAL);
            if (principal instanceof Principal who && who.userId() != null && !who.userId().isBlank()) {
                span.tag(ATTR_USER, who.userId());
            }
            // 人设指纹由 AgentContextAdvisor 拼装时放进上下文（ADR-0070）。取不到就不写这一格：
            // 空串在 Jaeger 里看起来像"这一版没有指纹"，比缺这一格更像一个结论。
            Object personaHash = client.getRequest().context().get(ContextKeys.PERSONA_HASH);
            if (personaHash instanceof String hash && !hash.isBlank()) {
                span.tag(ATTR_PERSONA_HASH, hash);
            }
            // 标准名，且要落到这一轮之后创建的每一条 span 上（见 SessionBaggageSpanProcessor）。
            tagSession(context, span, client);
            if (langfuse) {
                tagTraceInput(context, span, query);
            }
        }
        if (context instanceof ChatModelObservationContext model) {
            // 这一层在 advisor 链最里面，是真正发出去的那份（已脱敏、已拼人设与口径）。
            Prompt prompt = model.getRequest();
            String full = fullTextOf(prompt);
            if (captureContent) {
                span.tag(ATTR_PROMPT, truncate(full));
            }
            // 统计不受内容开关影响：条数与长度不是内容，它们是判断「历史进没进来」的证据。
            span.tag(ATTR_PROMPT_CHARS, (long) full.length());
            span.tag(ATTR_PROMPT_MESSAGES, (long) messageCountOf(prompt));
            span.tag(ATTR_PROMPT_HISTORY, (long) historyCountOf(prompt));
            // 摘要同样不受内容开关影响：关掉内容捕获之后，这是唯一还能回答「输入一样吗」的东西。
            span.tag(ATTR_PROMPT_SHA256, digest(full));
            span.tag(ATTR_TOOLS_DIGEST, toolsDigestOf(prompt));
            archiveForReplay(context, full);
            if (langfuse) {
                span.tag(LF_TYPE, "generation");
                if (captureContent) {
                    span.tag(LF_INPUT, truncate(full));
                }
            }
        }
        if (context instanceof ToolCallingObservationContext toolCall) {
            // 入参这会儿就有了；返回要等 onStop（那时才执行完）。
            String arguments = toolCall.getToolCallArguments();
            if (captureContent) {
                span.tag(ATTR_TOOL_ARGUMENTS, truncate(arguments));
            }
            if (langfuse) {
                // 类型显式写一遍：Langfuse 现在能从 gen_ai.operation.name 推出 tool，但那属于「它高兴
                // 才认」的兜底——实测定位时它在，换个版本就可能不在。入参不写的话 TOOL 那条输入是空的。
                span.tag(LF_TYPE, "tool");
                if (captureContent) {
                    span.tag(LF_INPUT, truncate(arguments));
                }
            }
        }
        if (langfuse) {
            tagTypeByName(context, span);
        }
    }

    /**
     * 把「谁在问、哪一段对话」写成标准属性，并让这一轮之后创建的 span 都带上（票 10）。
     *
     * <p>两件事必须同时做，缺一样都是「只有一部分 span 有」：
     * <ol>
     *   <li>已经开始的这一段（{@code chat_client}）与根 span 显式写——它们早于 baggage 生效；</li>
     *   <li>把两个值放进 baggage 并 {@code makeCurrent()}，之后由
     *       {@link SessionBaggageSpanProcessor} 拷到每一条新 span 上。</li>
     * </ol>
     *
     * <p>scope 存在 context 里、{@code onScopeClosed} 关掉：不还原则这个线程的下一个请求会继承
     * 上一个人的会话与用户，串号且查不出来。
     *
     * <p>一个值都没有时不装 baggage：装一个空 scope 只是多一次 makeCurrent。
     *
     * @param context 观察上下文（存 scope 用）
     * @param self    {@code chat_client} 自己的 span
     * @param client  ChatClient 的观察上下文（会话键与身份在这里）
     */
    private void tagSession(Observation.Context context, Span self, ChatClientObservationContext client) {
        Object sessionId = client.getRequest().context().get(ChatMemory.CONVERSATION_ID);
        String session = sessionId instanceof String id && !id.isBlank() ? id : null;
        Object principal = client.getRequest().context().get(ContextKeys.PRINCIPAL);
        String user = principal instanceof Principal who && who.userId() != null && !who.userId().isBlank()
                ? who.userId() : null;
        if (session == null && user == null) {
            return;
        }
        Span root = context.get(ROOT_SPAN_KEY) instanceof Span parent ? parent : null;
        if (session != null) {
            self.tag(ATTR_SESSION, session);
            if (root != null) {
                root.tag(ATTR_SESSION, session);
            }
        }
        if (user != null) {
            self.tag(ATTR_USER_ID, user);
            if (root != null) {
                root.tag(ATTR_USER_ID, user);
            }
        }
        // 用 Micrometer 的 baggage 而不是直接往 OTel Context 里塞：桥接层给子 span 选父用的它自己那份
        // context（OtelCurrentTraceContext），直接塞 OTel 的 current 进不去那份——实测子 span 上收不到。
        List<BaggageInScope> scopes = new ArrayList<>(2);
        if (session != null) {
            scopes.add(tracer.createBaggageInScope(ATTR_SESSION, session));
        }
        if (user != null) {
            scopes.add(tracer.createBaggageInScope(ATTR_USER_ID, user));
        }
        context.put(BAGGAGE_SCOPE_KEY, scopes);
    }

    /**
     * 这一段结束时把 baggage 还原。
     *
     * <p>不在 {@code onStop} 里关：那时 scope 还开着（{@code onStop} 先于 {@code onScopeClosed}），
     * 提前还原会让随后结束的父层读不到。
     *
     * @param context 观察上下文
     */
    @Override
    public void onScopeClosed(Observation.Context context) {
        if (!(context.get(BAGGAGE_SCOPE_KEY) instanceof List<?> scopes)) {
            return;
        }
        // 逆序关：每个 scope 记的是「挂上之前」的那份 context，顺序反了会还原成半个。
        for (int i = scopes.size() - 1; i >= 0; i--) {
            if (scopes.get(i) instanceof BaggageInScope scope) {
                scope.close();
            }
        }
    }

    /**
     * 把这一问写到**根** span 上：Langfuse 的 trace 级 input 只从根 observation 读。
     *
     * <p>根是 Boot 的 {@code http post /api/chat}，它自己不带业务语义，所以由这一层把值送上去。
     * {@link #ROOT_SPAN_KEY} 没有时（CLI、异步，没有 http 层）退回写自己。
     *
     * @param context 观察上下文（取 {@link #ROOT_SPAN_KEY}）
     * @param self    当前 span
     * @param query   用户原话
     */
    private static void tagTraceInput(Observation.Context context, Span self, String query) {
        Span root = context.get(ROOT_SPAN_KEY) instanceof Span parent ? parent : self;
        root.tag(LF_INPUT, truncate(query));
    }

    /**
     * 按 span 名补 Langfuse 类型：RAG 检索是 {@code retriever}，MCP 调用是 {@code tool}。
     *
     * <p>这两类不走 Spring AI 的 observation（是我们自己 `createNotStarted` 开的），类型只能按名字认。
     * 只认前缀，因为名字后半段带实例名。不认的话它们在 Langfuse 里一律是普通 span，看不出是一次检索
     * 还是一次工具调用。
     *
     * @param context 观察上下文
     * @param span    当前 span
     */
    private static void tagTypeByName(Observation.Context context, Span span) {
        String name = context.getName();
        if (name == null) {
            return;
        }
        if (name.startsWith("claw4j.rag")) {
            span.tag(LF_TYPE, "retriever");
        }
        else if (name.startsWith("mcp ")) {
            span.tag(LF_TYPE, "tool");
        }
    }

    @Override
    public void onStop(Observation.Context context) {
        Object stored = context.get(SPAN_KEY);
        if (!(stored instanceof Span span)) {
            return;
        }
        if (context instanceof ChatModelObservationContext model) {
            String reasoning = ModelReasoning.of(model.getResponse());
            if (captureContent && reasoning != null && !reasoning.isBlank()) {
                span.tag(ATTR_REASONING, truncate(reasoning));
            }
            if (langfuse && captureContent) {
                span.tag(LF_OUTPUT, truncate(completionTextOf(model.getResponse())));
            }
            recordTokenUsage(model);
            recordDuration(context, model);
            recordCost(model, span);
            tagCompletionStart(context, span);
            rememberGeneration(context, span);
        }
        if (context instanceof EmbeddingModelObservationContext embedding) {
            recordEmbedding(embedding, context);
        }
        if (context instanceof ChatClientObservationContext client) {
            if (langfuse && captureContent) {
                // 根 span 上的 output 是**最终答案**（也可能是工具收口后的那句话），不是原始模型返回：
                // Langfuse 的 trace 列表里那一列问的就是「这一轮最后回了什么」。
                Span root = context.get(ROOT_SPAN_KEY) instanceof Span parent ? parent : span;
                root.tag(LF_OUTPUT, truncate(answerTextOf(client)));
            }
            // 这里**不**清首块时间：流式下这一层的 onStop 早于 ChatModel 的 onStop，
            // 清了那一层就读到 null（实测）。过期由 FirstChunkTimes 自己按时间扫。

        }
        if (context instanceof ToolCallingObservationContext toolCall) {
            String result = toolCall.getToolCallResult();
            if (captureContent) {
                span.tag(ATTR_TOOL_RESULT, truncate(result));
                if (langfuse) {
                    span.tag(LF_OUTPUT, truncate(result));
                }
            }
            // 两条失败通道都要认：
            //   ① 异常：被框架的 ToolExecutionExceptionProcessor 吞成一条工具结果，观察本身不出错，
            //      所以 MeteredToolCallback 在 catch 里往 context 上记了一笔；
            //   ② 文本：Spring AI 自带的工具（Read 等）不抛异常，直接返回 "Error: …" 字符串——
            //      实测读一个越界路径就是这么回来的，只看异常会把失败记成成功。
            Object failure = context.get(CONTEXT_TOOL_FAILURE);
            String reportedError = reportedErrorType(result);
            if (failure instanceof String type && !type.isBlank()) {
                span.tag(ATTR_TOOL_OUTCOME, "error");
                span.tag(ATTR_ERROR_TYPE, type);
                span.error(new IllegalStateException(type));
            }
            else if (reportedError != null) {
                span.tag(ATTR_TOOL_OUTCOME, "error");
                span.tag(ATTR_ERROR_TYPE, reportedError);
                span.error(new IllegalStateException(reportedError));
            }
            else {
                span.tag(ATTR_TOOL_OUTCOME, "ok");
            }
        }
    }

    /**
     * 模型调用抛出来时补一条错误类型。
     *
     * <p>框架的 span 只会被标成 error，不会说是哪一类错（限流 / 超时 / 模型不存在 / 鉴权）。
     * 没有这个属性，失败 trace 只能按时间翻，没法按原因聚合。
     *
     * @param context 出错的观察上下文；异常本身挂在这个上下文上（{@code getError()}）
     */
    @Override
    public void onError(Observation.Context context) {
        Object stored = context.get(SPAN_KEY);
        Throwable error = context.getError();
        if (stored instanceof Span span && error != null) {
            span.tag(ATTR_ERROR_TYPE, error.getClass().getSimpleName());
        }
    }

    @Override
    public boolean supportsContext(Observation.Context context) {
        if (context instanceof ChatClientObservationContext
                || context instanceof ChatModelObservationContext
                || context instanceof EmbeddingModelObservationContext
                || context instanceof ToolCallingObservationContext) {
            return true;
        }
        // RAG 检索与 MCP 调用是我们自己开的普通 Observation，只为了补 langfuse.observation.type。
        // 关掉 Langfuse 时不接管它们：接管了也只是多存一个 Span 引用，白做。
        return langfuse && namedForLangfuse(context);
    }

    /**
     * 只按名字认的那几类（RAG 检索、MCP 调用）。
     *
     * @param context 观察上下文
     * @return 是不是需要补类型的普通 span
     */
    private static boolean namedForLangfuse(Observation.Context context) {
        String name = context.getName();
        return name != null && (name.startsWith("claw4j.rag") || name.startsWith("mcp "));
    }

    /**
     * 这一轮最终回给用户的那句话。
     *
     * <p>流式没有聚合结果（{@code getResponse()} 为 null）——那时不写，宁可空着也不要拿第一帧冒充答案。
     *
     * @param client ChatClient 的观察上下文
     * @return 回答正文；拿不到时是空串
     */
    private static String answerTextOf(ChatClientObservationContext client) {
        ChatClientResponse response = client.getResponse();
        return response == null ? "" : completionTextOf(response.chatResponse());
    }

    /**
     * 一次模型返回的正文。
     *
     * <p>先看 {@code getResults()} 是否为空再看 {@code getResult()}：后者在没有任何候选时直接对空列表
     * 取下标，异常会被导出线程吞掉，表现为「这条 span 少个属性」。
     *
     * @param response 模型返回，可为 null
     * @return 正文；没有时是空串
     */
    private static String completionTextOf(ChatResponse response) {
        if (response == null || response.getResults() == null || response.getResults().isEmpty()) {
            return "";
        }
        Generation result = response.getResult();
        if (result == null || result.getOutput() == null || result.getOutput().getText() == null) {
            return "";
        }
        return result.getOutput().getText();
    }

    /**
     * 工具的返回算不算「它失败了」。
     *
     * <p>Spring AI 自带的工具不抛异常，失败以文本回来：{@code DefaultToolExecutionExceptionProcessor}
     * 把异常渲染成 {@code Error: …}，自带的 {@code Read} 越界时也是这一形状（实测）。文本是这里唯一
     * 拿得到的信号，所以按框架自己的前缀认——这是**约定**，不是猜词：前缀改了要在这一处跟着改。
     *
     * <p>值取 {@code ToolReportedError} 而不是异常类名：它不是抛出型失败，混用会让「哪类错」失真。
     *
     * @param result 工具返回内容，可为 null
     * @return 失败类型；不是失败时返回 null
     */
    private static String reportedErrorType(String result) {
        if (result == null || result.isEmpty()) {
            return null;
        }
        // 结果可能是 JSON 串（带引号），两种形状都认。
        String head = result.startsWith("\"") && result.length() > 1 ? result.substring(1) : result;
        return head.startsWith("Error:") ? "ToolReportedError" : null;
    }

    /**
     * 记 token：两个标准 Counter + 两个标准 Histogram。
     *
     * <p>为什么两类都发：Counter 回答「今天花了多少」，Histogram 回答「单次调用多大」。
     * 标准把它们分开定义，并且明确说不要用直方图去加总量。
     *
     * @param model 模型调用观察上下文
     */
    private void recordTokenUsage(ChatModelObservationContext model) {
        Usage usage = usageOf(model);
        if (usage == null) {
            return;
        }
        String modelName = modelNameOf(model);
        recordTokens(METRIC_INPUT_TOKENS, METRIC_INPUT_TOKENS_DIST, usage.getPromptTokens(), modelName);
        recordTokens(METRIC_OUTPUT_TOKENS, METRIC_OUTPUT_TOKENS_DIST, usage.getCompletionTokens(), modelName);
        // 命中数怎么取见 CacheUsage：不在这里再写一遍「先看框架字段、再看 DeepSeek 原生 usage」。
        recordTokenCounter(METRIC_CACHE_READ_TOKENS, CacheUsage.readInputTokens(usage), modelName);
        recordTokenCounter(METRIC_CACHE_WRITE_TOKENS, usage.getCacheWriteInputTokens(), modelName);
    }

    /**
     * 记一档只有 Counter 的 token 用量。缓存那两个标准只定义了 Counter，没有 operation 直方图。
     *
     * @param counterName 标准 counter 名
     * @param tokens      数量，可为 null（没有就不记 0——0 会被读成「真的没命中」）
     * @param model       模型名
     */
    private void recordTokenCounter(String counterName, Long tokens, String model) {
        if (meters == null || tokens == null || tokens <= 0) {
            return;
        }
        Counter.builder(counterName).baseUnit("{token}").tags(tags(model, true))
                .register(meters).increment(tokens);
    }

    /**
     * 记一档 token 的用量与分布。
     *
     * @param counterName   标准 counter 名
     * @param histogramName 标准 histogram 名
     * @param tokens        数量，可为 null（这一轮没有数就不记 0——0 会被读成「没花钱」）
     * @param model         模型名
     */
    private void recordTokens(String counterName, String histogramName, Integer tokens, String model) {
        if (meters == null || tokens == null || tokens <= 0) {
            return;
        }
        String[] tags = tags(model, true);
        Counter.builder(counterName).baseUnit("{token}").tags(tags).register(meters).increment(tokens);
        DistributionSummary.builder(histogramName).baseUnit("{token}")
                .serviceLevelObjectives(TOKEN_BUCKETS).tags(tags).register(meters).record(tokens);
    }

    /**
     * 这次推理花了多久：标准 {@code gen_ai.client.inference.duration}。
     *
     * <p>与 Spring AI 自己那个 {@code gen_ai.client.operation} 并存：那个不是标准名，
     * 改框架的实现不在我们这儿；标准名由这一层补。
     *
     * @param context 观察上下文（起止时间由 onStart 存下）
     * @param model   模型调用上下文（取模型名做标签）
     */
    private void recordDuration(Observation.Context context, ChatModelObservationContext model) {
        if (meters == null || !(context.get(START_NANOS_KEY) instanceof Long startNanos)) {
            return;
        }
        // 用 DistributionSummary 而不是 Timer：Micrometer 的 Timer 单位固定 "seconds"，改不了；
        // 标准要 UCUM 的 "s"，差一个单位名，按单位匹配的看板就认不出来。
        double seconds = (System.nanoTime() - startNanos) / 1_000_000_000.0;
        DistributionSummary.builder(METRIC_INFERENCE_DURATION)
                .baseUnit("s")
                .serviceLevelObjectives(DURATION_BUCKETS)
                .tags(tags(modelNameOf(model), false))
                .register(meters)
                .record(seconds);
    }

    /**
     * 嵌入的用量与时长：标准给的两条专属 Histogram（ADR-0071）。
     *
     * <p>只发这两条，不发 Counter、不发成本：标准只定义了 operation 直方图，总量靠 {@code _sum}；
     * 而嵌入的单价还没进价格表——错峰窗口不区分模型，配上去夜里会按 DeepSeek 的半价算，那是错的数。
     *
     * <p>取的是**这一次调用**的数：一次检索被 {@code BatchingEmbeddingModel} 拆成几次请求时，
     * 这里就有几条，加起来才是这次检索的总量。合并后的那个数这里看不到，是已知缺口。
     *
     * @param context 嵌入的观察上下文（响应里有 usage）
     * @param raw     同一份上下文的基类型（起止时间存在它身上）
     */
    private void recordEmbedding(EmbeddingModelObservationContext context, Observation.Context raw) {
        if (meters == null) {
            return;
        }
        EmbeddingResponse response = context.getResponse();
        if (response == null || response.getMetadata() == null) {
            return;
        }
        EmbeddingResponseMetadata metadata = response.getMetadata();
        String model = metadata.getModel() == null || metadata.getModel().isBlank()
                ? "unknown" : metadata.getModel();
        Usage usage = metadata.getUsage();
        Integer tokens = usage == null ? null : usage.getPromptTokens();
        if (tokens != null && tokens > 0) {
            // 与 chat 同一套桶：跨模型比"单次调用多大"时，两边的桶边界必须一样。
            DistributionSummary.builder(METRIC_EMBEDDING_INPUT_TOKENS)
                    .baseUnit("{token}")
                    .serviceLevelObjectives(TOKEN_BUCKETS)
                    .tags(tags(OPERATION_EMBEDDINGS, model, true))
                    .register(meters)
                    .record(tokens);
        }
        if (raw.get(START_NANOS_KEY) instanceof Long startNanos) {
            double seconds = (System.nanoTime() - startNanos) / 1_000_000_000.0;
            DistributionSummary.builder(METRIC_EMBEDDING_DURATION)
                    .baseUnit("s")
                    .serviceLevelObjectives(DURATION_BUCKETS)
                    .tags(tags(OPERATION_EMBEDDINGS, model, false))
                    .register(meters)
                    .record(seconds);
        }
    }

    /**
     * 顺着父链找到 ChatClient 那一层的请求上下文，取出 executionId。
     *
     * <p>为什么不能直接用 {@code tracer.currentSpan()}：流式时 ChatClient 的 scope 在它返回 Flux 时
     * 就关了，ChatModel 订阅时当前 span 是一个中间层（实测叫 {@code stream}），不是 chat_client。
     * 而 {@code parentObservation} 是显式挂上去的，与 scope 开没开无关——所以这条链在同步与流式下都一样。
     *
     * @param context 模型调用的上下文
     * @return 这一轮的编号；不是从 ChatClient 进来的（测试、离线跑）为 null
     */
    private static String executionIdOf(Observation.Context context) {
        ObservationView parent = context.getParentObservation();
        // 上限只是防环：实测 advisor 链一层就能有 8 个以上，正常要走到 chat_client 得再多几层。
        for (int depth = 0; depth < 64 && parent != null; depth++) {
            Observation.ContextView view = parent.getContextView();
            if (view instanceof ChatClientObservationContext client) {
                Object id = client.getRequest().context().get(ContextKeys.EXECUTION_ID);
                return id instanceof String value && !value.isBlank() ? value : null;
            }
            parent = view.getParentObservation();
        }
        return null;
    }

    /**
     * 记下这一条 generation 的 trace/span，供异步质量评估把分数挂回它。
     *
     * <p>**不看 {@code langfuse} 开关**：质量评估与 Langfuse 出口是两件事，
     * 前者在只有通用 OTLP 出口时同样要能工作。没开观测时这个方法根本不会被调到
     * （handler 压根不存在），所以这里不需要再判开关。
     *
     * <p>后写覆盖：一轮里工具循环会打好几次模型，用户看到的是最后那一代的答案，
     * 被评估的也是它。
     *
     * @param context 观察上下文（取 {@link #EXECUTION_KEY}）
     * @param span    这一条 generation 的 span
     */
    private void rememberGeneration(Observation.Context context, Span span) {
        if (context.get(EXECUTION_KEY) instanceof String executionId) {
            GenerationRefs.mark(executionId, span.context().traceId(), span.context().spanId());
        }
    }

    /**
     *
     * <p>值来自 {@link FirstChunkTimes}：首块只有流式那一层看得见，而这一层在 {@code onStart}
     * 已经按父 span 把 executionId 接过来了。没收到任何分块就不写——Langfuse 会把空值当「不是流式」，
     * 而写一个编出来的时刻比空着更坏。
     *
     * @param context 观察上下文（取 {@link #EXECUTION_KEY}）
     * @param span    这一条 generation 的 span
     */
    private void tagCompletionStart(Observation.Context context, Span span) {
        if (!langfuse || !(context.get(EXECUTION_KEY) instanceof String executionId)) {
            return;
        }
        Instant first = FirstChunkTimes.of(executionId);
        if (first != null) {
            // Instant.toString() 就是 ISO 8601（2026-11-30T00:34:38.123Z），Langfuse 要的正是这个。
            span.tag(LF_COMPLETION_START, first.toString());
        }
    }

    /**
     * 这一轮花了多少钱：写 Langfuse 的 {@code gen_ai.usage.cost}，同时递增同名 Counter。
     *
     * <p><b>这不是 OTel 标准</b>（标准里没有 cost，价格不是技术事实），是 Langfuse 的映射。
     * 没配价的模型不写：0 会被读成「免费」，比空着更坏。
     *
     * <p>两个出口并排：span 属性回答「这一轮花了多少」，Counter 回答「一共花了多少」。只有 span 时，
     * 采样率一调低、或者只想看 Grafana，成本就整片消失——而同一份 token 走的是 Counter，
     * 那种场景下还在。
     *
     * @param model 模型调用上下文
     * @param span  这一段 span
     */
    private void recordCost(ChatModelObservationContext model, Span span) {
        Usage usage = usageOf(model);
        if (usage == null) {
            return;
        }
        long input = usage.getPromptTokens() == null ? 0 : usage.getPromptTokens();
        long output = usage.getCompletionTokens() == null ? 0 : usage.getCompletionTokens();
        // 命中那部分是输入的子集（标准原话 "including cached tokens"），单拎出来按命中价算。
        Long cached = CacheUsage.readInputTokens(usage);
        // 时刻取这一轮**结束**的时刻：供应商按请求完成时间计费（ADR-0047）。
        String modelName = modelNameOf(model);
        OptionalDouble cost = properties.costOf(modelName, input,
                cached == null ? 0L : cached, output, Instant.now());
        if (cost.isEmpty()) {
            return;
        }
        double amount = cost.getAsDouble();
        span.tag(LF_COST, amount);
        if (meters != null) {
            // 不带 modality：成本是总额，按模态拆只会把同一个数分成两行。
            Counter.builder(METRIC_COST).baseUnit("USD").tags(tags(modelName, false))
                    .register(meters).increment(amount);
        }
    }

    private static Usage usageOf(ChatModelObservationContext model) {
        if (model.getResponse() == null || model.getResponse().getMetadata() == null) {
            return null;
        }
        return model.getResponse().getMetadata().getUsage();
    }

    private static String modelNameOf(ChatModelObservationContext model) {
        String name = model.getResponse() == null || model.getResponse().getMetadata() == null
                ? null : model.getResponse().getMetadata().getModel();
        return name == null || name.isBlank() ? "unknown" : name;
    }

    /**
     * 标准要求的标签。
     *
     * @param model        模型名
     * @param withModality 是否带 {@code gen_ai.token.modality}——标准只要求 usage 计数器带，
     *                     直方图故意不按模态拆（跨模态百分位不可加）
     * @return 成对的 key/value
     */
    private String[] tags(String model, boolean withModality) {
        return tags(OPERATION_CHAT, model, withModality);
    }

    /**
     * 同 {@link #tags(String, boolean)}，但 operation 名由调用方给：嵌入那两条指标要写 {@code embeddings}。
     *
     * @param operation    标准要求必填的 operation 名（{@code chat} / {@code embeddings}）
     * @param model        模型名
     * @param withModality 是否带 {@code gen_ai.token.modality}
     * @return 成对的 key/value
     */
    private String[] tags(String operation, String model, boolean withModality) {
        List<String> tags = new ArrayList<>(8);
        tags.add("gen_ai.operation.name");
        tags.add(operation);
        tags.add("gen_ai.provider.name");
        tags.add(properties.providerName());
        tags.add("gen_ai.request.model");
        tags.add(model);
        if (withModality) {
            tags.add("gen_ai.token.modality");
            tags.add("text");
        }
        return tags.toArray(String[]::new);
    }

    /**
     * 最后一条 user 消息：这才是「用户问的那句话」，前面的 system 与历史都不算。
     *
     * @param prompt 这一轮的提示词
     * @return 用户原话；没有 user 消息时是空串
     */
    private static String userTextOf(Prompt prompt) {
        if (prompt == null || prompt.getInstructions() == null) {
            return "";
        }
        for (int i = prompt.getInstructions().size() - 1; i >= 0; i--) {
            Message message = prompt.getInstructions().get(i);
            if (message.getMessageType() == MessageType.USER) {
                return message.getText() == null ? "" : message.getText();
            }
        }
        return "";
    }

    /**
     * 整份提示词（人设 + 口径 + 历史 + 这一问）。逐条带角色，读起来才知道哪段是谁说的。
     *
     * @param prompt 这一轮的提示词
     * @return 渲染后的全文
     */
    private static String fullTextOf(Prompt prompt) {
        if (prompt == null || prompt.getInstructions() == null) {
            return "";
        }
        StringBuilder rendered = new StringBuilder();
        for (Message message : prompt.getInstructions()) {
            rendered.append('[').append(message.getMessageType()).append("] ")
                    .append(message.getText() == null ? "" : message.getText())
                    .append('\n');
        }
        return rendered.toString();
    }

    /**
     * 一段文本的摘要：SHA-256 的前 16 位十六进制。
     *
     * <p>取 16 位而不是全长：它的用途是"两次是不是同一份"，碰撞概率对这件事已经足够低，
     * 而长度短到能在 trace 列表里一眼比对。
     *
     * <p>算不出来时返回 {@code n/a} 而不是抛：观测是旁路，不该成为一轮回答失败的原因。
     * JDK 必带 SHA-256，真缺了说明运行时被人换过，那时候宁可缺一个属性。
     *
     * @param text 原文，可为 null（按空串算）
     * @return 16 位十六进制，或 {@code n/a}
     */
    static String digest(String text) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest((text == null ? "" : text).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 8);
        }
        catch (NoSuchAlgorithmException missing) {
            return "n/a";
        }
    }

    /**
     * 这一轮发给模型的工具清单摘要。名字排序后取摘要——工具给出来的顺序不该影响它。
     *
     * <p>一个工具都没有时写 {@code none}，不写空串的摘要：那个固定值读的人认不出来，
     * 而"这一轮没有任何工具"本身就是一条信息。
     *
     * @param prompt 这一轮的提示词
     * @return 摘要，或 {@code none}
     */
    static String toolsDigestOf(Prompt prompt) {
        if (prompt == null || !(prompt.getOptions() instanceof ToolCallingChatOptions options)
                || options.getToolCallbacks() == null || options.getToolCallbacks().isEmpty()) {
            return "none";
        }
        TreeSet<String> names = new TreeSet<>();
        options.getToolCallbacks().forEach(callback -> names.add(callback.getToolDefinition().name()));
        return names.isEmpty() ? "none" : digest(String.join("\n", names));
    }

    /**
     * span 放不下时把整份提示词存一份。
     *
     * <p><b>只在被截断时存</b>：{@code claw4j.prompt} 已经能放下 4000 字符，短提示词 span 里是全的，
     * 再存一遍只是把同一段业务文本多暴露一处。存档的理由只有"补上被截断的那部分"。
     *
     * <p>失败只 DEBUG：观测是旁路，存档写不进去不该让这一轮回答挂掉。用 DEBUG 不用 WARN，
     * 是因为它每轮都会试，库短暂连不上会刷满日志——而这条信息在 {@code prompt-archive} 的指标里有。
     *
     * <p>包内可见而不是私有：这条旁路与 span 无关，能直接驱动它验（不必为了一个"存不存"
     * 的判断搭一套 OTel tracer 夹具）。
     *
     * @param context 当前 observation 上下文（编号从里面取）
     * @param full    整份提示词
     */
    void archiveForReplay(Observation.Context context, String full) {
        if (full == null || full.length() <= MAX_CHARS) {
            return;
        }
        Object executionId = context.get(EXECUTION_KEY);
        if (!(executionId instanceof String id) || id.isBlank()) {
            // 没有编号就没法按 trace 取回来，存了也只能靠全文搜——那正是存档要避免的事。
            return;
        }
        PromptArchive sink = archive.get();
        if (sink == null) {
            return;
        }
        try {
            sink.archive(id, full);
        }
        catch (RuntimeException failure) {
            log.debug("提示词存档这一轮没写成功（不影响回答）", failure);
        }
    }

    /**
     * 截断到 {@value #MAX_CHARS} 字符：**留头也留尾**，中间标注省略了多少。
     *
     * <p>只留头（原来的做法）在多轮 + 开 RAG 时会把「这一问」切掉——实测 4017 字符的第二轮，
     * 提问正好落在被切掉的那半，排障时最想看的东西没了。头留人设与工具清单，尾留注入资料与提问。
     *
     * @param text 原文，可为 null
     * @return 截断后的文本
     */
    private static String truncate(String text) {
        if (text == null) {
            return "";
        }
        if (text.length() <= MAX_CHARS) {
            return text;
        }
        int omitted = text.length() - HEAD_CHARS - TAIL_CHARS;
        return text.substring(0, HEAD_CHARS)
                + "\n\n…（省略 " + omitted + " 字符）…\n\n"
                + text.substring(text.length() - TAIL_CHARS)
                + "\n…（全文 " + text.length() + " 字符）";
    }

    /**
     * 提示词里的消息条数。
     *
     * @param prompt 这一轮的提示词
     * @return 条数；没有提示词时为 0
     */
    private static int messageCountOf(Prompt prompt) {
        return prompt == null || prompt.getInstructions() == null ? 0 : prompt.getInstructions().size();
    }

    /**
     * 上下文条数：不算 system，也不算最后那条 user——剩下的是历史。
     *
     * <p>「带了几条历史」这个问题只能这么数：历史与 system 都是 advisor 注入的普通消息，
     * 消息对象上不带「我是历史」的标记。
     *
     * @param prompt 这一轮的提示词
     * @return 历史条数
     */
    private static int historyCountOf(Prompt prompt) {
        if (prompt == null || prompt.getInstructions() == null) {
            return 0;
        }
        int counted = 0;
        int size = prompt.getInstructions().size();
        for (int i = 0; i < size; i++) {
            Message message = prompt.getInstructions().get(i);
            if (message.getMessageType() == MessageType.SYSTEM) {
                continue;
            }
            boolean lastUser = i == size - 1 && message.getMessageType() == MessageType.USER;
            if (lastUser) {
                continue;
            }
            counted++;
        }
        return counted;
    }
}
