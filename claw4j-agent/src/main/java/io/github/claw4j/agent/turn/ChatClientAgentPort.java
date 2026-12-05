package io.github.claw4j.agent.turn;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.Observation;
import io.github.claw4j.governance.approval.ElevationAudit;
import io.github.claw4j.governance.approval.Elevations;
import io.github.claw4j.governance.audit.AuditErrorCode;
import io.github.claw4j.governance.audit.AuditEvent;
import io.github.claw4j.governance.audit.AuditStatus;
import io.github.claw4j.governance.audit.RunOutcome;
import io.github.claw4j.governance.audit.ToolCallAudit;
import io.github.claw4j.observability.FirstChunkTimes;
import io.github.claw4j.observability.ObservabilityProperties;
import io.github.claw4j.observability.SessionBaggageSpanProcessor;
import io.github.claw4j.observability.quality.QualityEvaluation;
import io.github.claw4j.agent.channel.ConversationDelivery;
import io.github.claw4j.agent.channel.DeliveryTarget;
import io.github.claw4j.agent.persona.AgentProperties;
import io.github.claw4j.agent.session.SessionScopeProperties;
import io.github.claw4j.agent.session.SessionKeys;
import io.github.claw4j.tool.ToolCatalog;
import io.github.claw4j.domain.NotifyPolicy;
import io.github.claw4j.domain.port.AgentPort;
import io.github.claw4j.domain.port.InboundMessage;
import io.github.claw4j.domain.port.MessageAudit;
import io.github.claw4j.domain.audit.MessageOutcome;
import io.github.claw4j.domain.port.OutboundMessage;
import io.github.claw4j.domain.untrusted.OutboundText;
import io.github.claw4j.domain.turn.TurnEvent;
import io.github.claw4j.domain.turn.TurnEventSink;
import io.github.claw4j.model.observation.ModelReasoning;
import io.github.claw4j.exec.ApprovalPendingStop;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.document.Document;
import org.springframework.ai.model.tool.ToolCallDecisions;
import org.springframework.ai.model.tool.ToolCallLimitExceededException;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * {@link AgentPort} 的默认实现：把入站消息喂给 ChatClient，把回答包成出站消息。
 *
 * <p>这是 Agent 对外唯一的门，通道、测试、MCP 入口都走这里，于是「换编排方式」被收在模块内部，
 * 外部不受影响。
 *
 * <p>{@link #stream} 会阻塞到流结束才返回，由调用方决定在哪个线程调用它。飞书那种「立刻 ACK
 * 再异步回推」就靠这个：通道收到事件后立刻返回，把 stream 丢给业务线程池，结果再通过主动推送
 * 接口发回去（ADR-0009）。
 *
 * <p>中断契约（见 {@link AgentPort#stream}）靠 {@code blockLast()} 满足：等待时响应中断，
 * 客户端断开后通道 {@code cancel(true)}，这里立刻以异常结束，而不是把整条模型流烧完。
 *
 * <p><b>这一个类只编排时序</b>：拿锁、开 span、调模型、收尾。四件相邻的事各有住处——
 * 会话键在 {@link SessionAddress}，斜杠命令在 {@link SlashCommands}，请求拼装在
 * {@link PromptComposer}，记账与投递在 {@link TurnRecorder}。它们的共同点只是「一轮里都要用到」，
 * 而不是「属于门面」：此前它们挤在同一个文件里，读一遍主路径要跨过一百多行观测细节。
 */
public class ChatClientAgentPort implements AgentPort, TaskLauncher {

    private static final Logger log = LoggerFactory.getLogger(ChatClientAgentPort.class);

    /**
     * 撞上工具调用上限时回给用户的那一句。
     *
     * <p>只说「停了」不够：用户会以为是自己那句话有问题。要说清是这个动作被反复调了太多次，
     * 以及下一步能做什么（把要求说细一点）。
     */
    public static final String TOOL_CALL_CAPPED =
            "这一步做了太多次，我先停下。请把要求说得更具体一些（查哪张表、哪段时间），"
                    + "我再试一次。";

    /**
     * 框架那句超限原文的稳定片段（小写后比）。
     *
     * <p>{@code ToolCallLimits.check} 只产两句：{@code Tool call limit (3) exceeded for tool 'X'…}
     * 与 {@code Total tool call limit (6) exceeded for this turn…}，两句都含这一截。用它做兜底，
     * 是因为只剩这一条能把「用户拿到英文报错」挡住；它是最后一道，不是主判据。
     */
    private static final String CAPPED_MESSAGE_MARK = "tool call limit (";

    /** 会话定位（两个键的形状）。 */
    private final SessionAddress address;

    /** 斜杠命令：不进模型、当场办的那条路。 */
    private final SlashCommands commands;

    /** 这一轮的请求怎么拼。 */
    private final PromptComposer composer;

    /** 记账与收尾：span、审计、额度、投递。 */
    private final TurnRecorder recorder;

    /**
     * 一段对话的串行化（ADR-0026 决定二）。可以为 null：没有它时两条并发消息各跑各的，也就是串行化
     * 之前的行为。这不是降级更好，是让只装配了 ChatClient 的调用方（例子、测试）不必凭空造一个
     * 调度器。
     *
     * <p>它必须包在最外层，不能包进请求拼装里：套在里面时 run 已经开出来了，审计里会多出
     * 一条并行的事，「这段对话同时只有一个 run」就不成立。
     */
    private final ConversationLane lane;

    /** 这一轮是哪个 agent 在跑，只用于审计归属（ADR-0037 票 01）。 */
    private final String agentId;

    /** 消息审计（ADR-0037 票 04）。默认空实现：没有审计设施时不写消息行。 */
    private final MessageAudit messageAudit;

    /**
     * 观测注册表。只用来量一件事：流式的**首字延迟**。
     *
     * <p>为什么框架给不了：{@code chat <模型>} 那条 span 量的是模型 API 那一段（实测 800ms），
     * 而用户等到第一个字是另一段时间（实测整轮 10.4 秒）。中间那截没有 span 覆盖，
     * 于是「为什么回答这么久才出现」在 trace 上永远缺一块。
     */
    private final ObservationRegistry observations;

    /** 指标注册表。只用来记标准指标 {@code gen_ai.client.inference.time_to_first_chunk}。 */
    private final MeterRegistry meters;

    /** 供应商名，标准指标 {@code gen_ai.provider.name} 的值。 */
    private final String providerName;

    /**
     * 质量评估。没装时为 null——观测关着时它不存在，那时一个问题都不该多问一次模型。
     */
    private final QualityEvaluation quality;

    /**
     * 账号级 token 额度（ADR-0059）。null 表示这一层不在场。
     *
     * <p>它只在两处出现：进门前问一次、收尾时记一笔。中间那条路（拼提示词、工具循环、流式分块）
     * 一行都不用改——额度是"能不能开跑"，不是流程的一部分。
     */
    private final TokenQuota quota;

    /**
     * 全局并发位（ADR-0059）。null 表示不设上限。
     *
     * <p>拿位在会话锁<b>之外</b>（见 {@link #inLane}）：先拿全局位、再进锁。反过来会让一群人在
     * 会话锁上排队时占满全局位，等于把"排队"变成了"占坑"。
     */
    private final TurnSlots slots;

    /**
     * 这一轮的过程发到哪去（会话事件流）。null = 没人看，推理事件一条都不发。
     *
     * <p>与 {@link io.github.claw4j.agent.observability.ToolEventObservationHandler} 同一个出口，
     * 但走的是另一条路：工具事件从框架自己的观测上翻，推理只能从流式帧上取，而那一帧只在这里
     * 拿得到。两处都用 chatId 当会话键——{@code ChatTurnController#publish} 用的就是这个值。
     */
    private final TurnEventSink turnEvents;

    /** 推理要不要发（{@code claw4j.agent.reasoning}）。关着时这条路上一次都不调取值。 */
    private final boolean reasoningVisible;

    /**
     * 只连 ChatClient 的门：无压缩、无投递、无观测、无审计。
     *
     * <p>给测试与最小例子用。它等价于 {@code builder(chatClient).build()}，留着是因为「一个
     * ChatClient 就能起一个门」这件事本身值得一行说出来。
     *
     * @param chatClient 对话客户端，必填
     */
    public ChatClientAgentPort(ChatClient chatClient) {
        this(builder(chatClient));
    }

    /** 由 builder 装好的门；依赖都已拆到四个协作者里。 */
    private ChatClientAgentPort(Builder builder) {
        ChatClient chatClient = Objects.requireNonNull(builder.chatClient, "chatClient");
        this.address = new SessionAddress(builder.scopes);
        this.commands = new SlashCommands(builder.elevations, builder.elevationAudit);
        this.composer = new PromptComposer(chatClient, builder.catalog, builder.providerKey,
                builder.elevations, builder.progressCards, builder.intents,
                builder.turnTimeout, builder.clock, builder.agentId);
        this.recorder = new TurnRecorder(builder.audit, builder.delivery);
        this.lane = builder.lane;
        this.agentId = builder.agentId;
        this.messageAudit = builder.messageAudit == null ? MessageAudit.NONE : builder.messageAudit;
        this.observations = builder.observations;
        this.meters = builder.meters;
        this.quality = builder.quality;
        this.quota = builder.quota;
        this.slots = builder.slots;
        this.turnEvents = builder.turnEvents;
        this.reasoningVisible = builder.visibility.reasoningVisible();
        this.providerName = builder.providerKey == null || builder.providerKey.isBlank()
                ? ObservabilityProperties.DEFAULT_PROVIDER_NAME : builder.providerKey;
    }

    /**
     * 开始装一个门。所有依赖都有默认值（缺席 = 这项能力不在场），因此最小调用只要一个 ChatClient。
     *
     * @param chatClient 对话客户端，必填
     * @return builder
     */
    public static Builder builder(ChatClient chatClient) {
        return new Builder(chatClient);
    }

    /**
     * 门的装配器。
     *
     * <p>从十三个位置参数的重载改成一个 builder：原先每加一个依赖就多一个构造器（实测堆到 13 个），
     * 而调用方要点着参数数位置才知道第四个 {@code null} 是压缩器还是投递。名字在这里是免费的。
     */
    public static final class Builder {

        private final ChatClient chatClient;
        private ConversationDelivery delivery;
        private SessionScopeProperties scopes;
        private ConversationLane lane;
        private ToolCallAudit audit;
        private io.github.claw4j.agent.progress.ProgressCards progressCards;
        private io.github.claw4j.agent.intent.StandingIntents intents;
        private ToolCatalog catalog;
        private String providerKey;
        private Elevations elevations;

        /** 提权切换的落点（ADR-0068）；为空时只打日志不记账——那是单测里的形态。 */
        private ElevationAudit elevationAudit;
        private Duration turnTimeout = AgentProperties.DEFAULT_TURN_TIMEOUT;

        private String agentId = AuditEvent.Scope.UNKNOWN_AGENT;

        private MessageAudit messageAudit = MessageAudit.NONE;
        private ObservationRegistry observations = ObservationRegistry.NOOP;

        /** 账号级 token 额度（ADR-0059）。null = 这层不在场。 */
        private TokenQuota quota;

        /** 全局并发位（ADR-0059）。null = 不设上限。 */
        private TurnSlots slots;

        /** 会话事件流。null = 没人看（测试、只起 Agent 的部署）。 */
        private TurnEventSink turnEvents;

        /** 过程可见性。不设时取默认值：推理开、工具只报名字。 */
        private TurnVisibilityProperties visibility = TurnVisibilityProperties.defaults();

    private MeterRegistry meters;
        private QualityEvaluation quality;
        private Clock clock = Clock.systemUTC();

        private Builder(ChatClient chatClient) {
            this.chatClient = chatClient;
        }

        /**
         * @param value 结果投递，可以为 null（没有推送实现时不推）
         * @return this
         */
        public Builder delivery(ConversationDelivery value) {
            this.delivery = value;
            return this;
        }

        /**
         * @param value 键的分段规则（dmScope / groupScope），可以为 null（按默认值）
         * @return this
         */
        public Builder scopes(SessionScopeProperties value) {
            this.scopes = value;
            return this;
        }

        /**
         * @param value 对话串行化，可以为 null（不串行）
         * @return this
         */
        public Builder lane(ConversationLane value) {
            this.lane = value;
            return this;
        }

        /**
         * @param value 审计规则层，可以为 null（这个部署没开审计）
         * @return this
         */
        public Builder audit(ToolCallAudit value) {
            this.audit = value;
            return this;
        }

        /**
         * @param value 进度卡存储，可以为 null（这个部署没开会话存储：工具清单原样给）
         * @return this
         */
        public Builder progressCards(io.github.claw4j.agent.progress.ProgressCards value) {
            this.progressCards = value;
            return this;
        }

        /**
         * @param value 意图存储，可以为 null（这个部署不做匹配）
         * @return this
         */
        public Builder intents(io.github.claw4j.agent.intent.StandingIntents value) {
            this.intents = value;
            return this;
        }

        /**
         * @param value 工具清单，可以为 null（按"只有全局层"解析）
         * @return this
         */
        /**
         * @param value 观测注册表，可以为 null（按 {@link ObservationRegistry#NOOP} 处理）
         * @return this
         */
        public Builder observations(ObservationRegistry value) {
            this.observations = value == null ? ObservationRegistry.NOOP : value;
            return this;
        }

        /**
         * 指标注册表。给了才记标准指标 {@code gen_ai.client.inference.time_to_first_chunk}。
         *
         * @param value 指标注册表，可为 null（不记指标）
         * @return 这个 builder
         */
        public Builder meters(MeterRegistry value) {
            this.meters = value;
            return this;
        }

        /**
         * 质量评估。给 null 表示这个部署不做在线评估（观测关着、或质量开关关着）。
         *
         * @param value 评估器，可为 null
         * @return 这个 builder
         */
        public Builder quality(QualityEvaluation value) {
            this.quality = value;
            return this;
        }

        public Builder catalog(ToolCatalog value) {
            this.catalog = value;
            return this;
        }

        /**
         * @param value 当前供应商名，可以为 null（"按模型"那层不生效）
         * @return this
         */
        public Builder providerKey(String value) {
            this.providerKey = value;
            return this;
        }

        /**
         * @param value 提权状态，可以为 null（这一族命令没开）
         * @return this
         */
        public Builder elevations(Elevations value) {
            this.elevations = value;
            return this;
        }

        /**
         * @param value 提权切换的落点，可以为 null（不记：纯单测或没有账本的部署）
         * @return this
         */
        public Builder elevationAudit(ElevationAudit value) {
            this.elevationAudit = value;
            return this;
        }

        /**
         * @param value 账号级 token 额度，可以为 null（这一层不在场：不查也不记）
         * @return this
         */
        public Builder quota(TokenQuota value) {
            this.quota = value;
            return this;
        }

        /**
         * @param value 全局并发位，可以为 null（不设上限，也就是加这条闸之前的行为）
         * @return this
         */
        public Builder slots(TurnSlots value) {
            this.slots = value;
            return this;
        }

        /**
         * @param value 会话事件流，可以为 null（没人看时不发推理事件）
         * @return this
         */
        public Builder turnEvents(TurnEventSink value) {
            this.turnEvents = value;
            return this;
        }

        /**
         * @param value 过程可见性，为 null 时取默认值（推理开、工具只报名字）
         * @return this
         */
        public Builder visibility(TurnVisibilityProperties value) {
            this.visibility = value == null ? TurnVisibilityProperties.defaults() : value;
            return this;
        }

        /**
         * @param value 一轮最多跑多久；{@link Duration#ZERO} 表示不设墙钟
         * @return this
         */
        public Builder turnTimeout(Duration value) {
            this.turnTimeout = value == null ? AgentProperties.DEFAULT_TURN_TIMEOUT : value;
            return this;
        }

        /**
         * 这一轮是哪个 agent 在跑，只用于审计归属（ADR-0037 票 01）。
         *
         * <p>空值落成 {@code unknown}：取不到也要留一个可数的值，与 OpenClaw 的
         * {@code agentId} 必填同一个要求。
         *
         * @param value 部署级 agent 名，可为 null
         * @return 这个 builder
         */
        public Builder agentId(String value) {
            this.agentId = value == null || value.isBlank()
                    ? AuditEvent.Scope.UNKNOWN_AGENT : value;
            return this;
        }

        /**
         * 消息审计的落点（ADR-0037 票 04）。
         *
         * <p>只在这一层记「这条消息处理完了 / 没处理成」：它是入站消息真正开始跑的地方，
         * 而 executionId 也在这里才有。被跳过的那种（重复投递）在入站派发器那一侧记。
         *
         * @param value 消息审计，null 表示不写消息行
         * @return 这个 builder
         */
        public Builder messageAudit(MessageAudit value) {
            this.messageAudit = value == null ? MessageAudit.NONE : value;
            return this;
        }

        /**
         * @param value 算截止时刻的钟，为 null 时用系统钟
         * @return this
         */
        public Builder clock(Clock value) {
            this.clock = value == null ? Clock.systemUTC() : value;
            return this;
        }

        /**
         * @return 装好的门
         */
        public ChatClientAgentPort build() {
            return new ChatClientAgentPort(this);
        }
    }

    /**
     * 跑一轮，就地返回这一轮的回答。
     *
     * <p>这一进一出之间没有「一件事」，只有一轮（ADR-0027）：拿到消息、生成编号、调模型、把回答
     * 交回去。编号不落任何表，答完即作废，连续性靠会话键而不靠它。
     *
     * <p>审计的两条事件包住整轮：进门 {@code agent.run.started}，出门
     * {@code agent.run.finished}。少了开始那一条，跑了多久、两条并发的先后都只能靠时间戳猜。
     *
     * <p>额度记在目标上（ADR-0027 决定五）：出门把这轮的 token 记到这段会话的目标上，撞上预算就进
     * {@code budget_limited}——那是目标的状态，不是这一轮的状态。「这一轮绕了太多次」是另一件事，
     * 由工具循环的熔断在上限处截断。
     *
     * <p>结果只回到它开始的那段对话（ADR-0027 决定四）：就地回答过的地址不再推，推一遍就是同一条
     * 内容出现两次；定时任务与审批续跑没有人等，才按通知策略推出去。
     *
     * @param message 入站消息
     * @return 出站消息，带这一轮的 {@code executionId}
     */
    @Override
    public OutboundMessage reply(InboundMessage message) {
        Objects.requireNonNull(message, "message");
        if (!enterSlots()) {
            return OutboundMessage.of(message.chatId(), ConversationLane.BUSY_REPLY, null);
        }
        try {
            Turn turn = inLane(message, () -> answer(message, TurnRecorder.addressOf(message)));
            // 出站剥离：包装头、数据块标签、纯文本工具调用块都不该让用户读到（票 02）。
            // 存进会话记忆的仍是原文——模型下一轮需要知道那段内容从哪来。
            return OutboundMessage.of(message.chatId(), OutboundText.clean(turn.text()), turn.executionId());
        }
        finally {
            leaveSlots();
        }
    }

    /**
     * 没有人说话，但有一件事该做了（P04）：到点的定时任务从这里进来。
     *
     * <p>与 {@link #reply} 只差一件事：这一轮有没有就地回答的地址。有的话那一个地址不再推，
     * 否则同一条内容会出现两遍；没有的话结果按通知策略送到登记过的每一个地址，而
     * {@link NotifyPolicy#SILENT} 下一条都不推，那是任务主人选的那一档。
     *
     * <p>开 run、鉴权、工具、预算、收尾全走同一条路：定时任务不是第二种执行方式，只是提问的人
     * 不在场的那一种。
     *
     * @param message 到点的那一次提问
     * @return 这一轮的回答；模型侧抛异常时为空
     */
    @Override
    public Optional<String> launch(InboundMessage message) {
        Objects.requireNonNull(message, "message");
        // 没有"跑不跑得了"的前置条件了：开一轮不需要任何存储（ADR-0027），
        // 于是这里唯一能返回空的地方是模型那一侧抛了异常——那由调用方记一次失败。
        //
        // 并发位满了是另一种情况：它不是失败，是"这次没排上"。回那句话而不是空，
        // 空会让调度那边把它记成失败，而失败率是运维会去追的数。
        if (!enterSlots()) {
            log.warn("并发位满了，这次定时运行没开：chatId={}", message.chatId());
            return Optional.of(ConversationLane.BUSY_REPLY);
        }
        try {
            return Optional.ofNullable(inLane(message, () -> answer(message, null)).text());
        }
        finally {
            leaveSlots();
        }
    }

    @Override
    public void stream(InboundMessage message, Consumer<OutboundMessage> onChunk) {
        Objects.requireNonNull(message, "message");
        Objects.requireNonNull(onChunk, "onChunk");
        if (!enterSlots()) {
            // 与"这段对话在跑"同一句话：用户分不出两种忙，也不需要分。
            // 形状按 AgentPort 的约定：一帧正文 + 一帧空文本收尾，正文那帧不能带 finalChunk。
            log.warn("并发位满了，这一路流式没开：chatId={}", message.chatId());
            onChunk.accept(OutboundMessage.chunk(message.chatId(), ConversationLane.BUSY_REPLY));
            onChunk.accept(OutboundMessage.of(message.chatId(), "", null));
            return;
        }
        try {
            if (lane == null) {
                streamInLane(message, onChunk);
                return;
            }
            String key = ConversationLane.addressOf(
                    address.conversationKeyOf(message, SessionKeys.ownerOf(message.principal())));
            try {
                lane.run(key, () -> {
                    streamInLane(message, onChunk);
                    return null;
                });
            } catch (LaneBusyException busy) {
                // 与 reply 同一条口径：说话，不沉默。最后那一帧空文本是"这一路结束"的约定，
                // 没有它，调用方的流永远不会完成。
                //
                // 正文必须走 chunk（finalChunk=false）：带上 finalChunk 的那一帧在通道那边被当成
                // 结束信号、正文直接丢掉，用户只会看到连接断了、一个字没有，而且 done 会来两次。
                log.warn("这段对话还在处理上一句，这一路流式没等到：chatId={}", message.chatId());
                onChunk.accept(OutboundMessage.chunk(message.chatId(), ConversationLane.BUSY_REPLY));
                onChunk.accept(OutboundMessage.of(message.chatId(), "", null));
            }
        }
        finally {
            leaveSlots();
        }
    }

    /** 这一轮的结果：编号与回答。两个都可能为空——命令类回执既没有编号，也没有调模型。 */
    private record Turn(String executionId, String text) {
    }

    /**
     * 跑一轮：认命令、开 run、调模型、记账与收尾。
     *
     * @param message 入站消息
     * @param answeredAt 这一轮已经就地回答过的地址；null 表示没有人在等结果（定时任务、服务端续跑），
     *     于是按策略推给每一个登记过的地址
     * @return 这一轮的回答；命令类回执没有 {@code executionId}
     */
    private Turn answer(InboundMessage message, DeliveryTarget answeredAt) {
        String owner = SessionKeys.ownerOf(message.principal());
        String conversationKey = address.conversationKeyOf(message, owner);
        // 会话 id 就是会话键（ADR-0026 修订）：没有段，先算它没有副作用。
        String sessionId = address.sessionIdOf(message, owner);
        // /elevated 与"跑一轮"同层：认出来就当场办、回一句话，不进模型也不开 run
        // （OpenClaw：纯命令消息绕过队列和模型）。它改的是"这条对话"的档，所以传 conversationKey
        // 而不是 sessionId——定时任务那一轮的 sessionId 是它自己的一次性键，给提权不该落在那里。
        long inboundAt = System.nanoTime();
        SlashCommands.Parsed parsed = commands.parse(message, conversationKey);
        if (parsed.reply().isPresent()) {
            // 命令也是"处理完了"：它没调模型，但它确实是这条消息的结局。
            auditInbound(message, null, MessageOutcome.COMPLETED, null, inboundAt);
            return new Turn(null, parsed.reply().get());
        }
        // 这一轮的编号（ADR-0027）：本地生成，不落任何表。它只在三处用——审计的两条事件、
        // trace 的一段 span、返回给调用方的回执。
        // 名字叫 executionId（ADR-0038）：它上面那层"可能跨轮共享的关联"我们没有，
        // 也没有任何"按 executionId 取回一件事"的接口，因为一轮答完它就作废了。
        String executionId = UUID.randomUUID().toString();

        // 账号级额度（ADR-0059）：进门先问。放在斜杠命令之后——命令不调模型，不该被额度挡。
        // 撞线不是失败，是"今天用完了"：回一句话、记一条 completed 的入站，不开 run。
        // 把它写成 failed 的话，运维看到的失败率里会混进一多半正常的额度拒绝。
        Optional<String> overQuota = quota == null ? Optional.empty() : quota.refuse(message.principal());
        if (overQuota.isPresent()) {
            auditInbound(message, null, MessageOutcome.COMPLETED, null, inboundAt);
            return new Turn(null, overQuota.get());
        }
        // 审计的"这一轮开始"。与结束那条成对：只有结束的话，跑了多久、两条并发的先后都只能靠时间戳猜。
        // 两列都带进审计（ADR-0037 第三批）：去掉段之后 session_key 与 session_id 同值，
        // 仍按两列写——OpenClaw 两列都在（audit-event-store.ts:97-98），而"将来会不会重新分开"
        // 是下一次改形状时的事，读侧不该因为今天的巧合而少一列。
        AuditEvent.Scope auditScope = AuditEvent.Scope.of(executionId, conversationKey, sessionId, agentId,
                message.principal(), message.channel());
        recorder.runStarted(auditScope);
        try {
                ChatResponse response;
                String text;
                response = composer.compose(message, owner, sessionId, conversationKey,
                                parsed.text(), executionId)
                        .call()
                        .chatResponse();
                // 出门再扣（ADR-0059）：框架在最终那条响应里已经把工具循环每一轮的 usage 累加好了
                // （ToolCallingAdvisor 的 UsageAccumulator），所以这里拿到的就是这一轮的总账。
                if (quota != null) {
                    quota.charge(message.principal(), response);
                }
                text = cappedText(response);
                recordEmptyAnswer(text, message.channel());
                evaluateQuality(parsed.text(), text, executionId, documentsFromMetadata(response));
                // 日志敢打全文，是因为脱敏已经在 Advisor 链上做完；哪天有人在链路之外打日志，
                // 这里会立刻出现原始值。
                log.debug("出站回答 chatId={} executionId={} text={}", message.chatId(), executionId, text);
                recorder.closeTurn(auditScope, text,
                        TurnRecorder.pushTargetOf(answeredAt, message), message.notifyPolicy());
                auditInbound(message, executionId, MessageOutcome.COMPLETED, null, inboundAt);
                return new Turn(executionId, text);
            } catch (RuntimeException | Error failure) {
                auditInbound(message, executionId, MessageOutcome.FAILED, null, inboundAt);
                // 取消 / 超时 / 客户端走了各记各的（ADR-0037 票 01）：一律记 failed 的话，
                // 「这轮是被谁掐掉的」「是不是模型太慢」在审计里问不出来。
                RunOutcome outcome = RunOutcome.of(failure);
                recorder.runFinished(auditScope, outcome.status(), outcome.errorCode());
                throw failure;
            }
    }

    /**
     * 记一条「这条入站消息处理完了」。
     *
     * <p>放在轮次的收尾，而不是入口：入口还不知道结局。代价是这一行晚一点落库，
     * 换来的是它带着 executionId——"这条消息是被哪一轮答的"只有这一个键连得起来。
     *
     * <p>消息编号传 null：{@link InboundMessage} 上没有这个字段（它是通道侧的寻址键，
     * 不是平台的消息 id）。代价是这类行不参与来源键去重——平台重投时靠入站派发器那一侧的
     * {@code duplicate} 挡住，这里不必再挡一次。
     *
     * @param message 入站消息
     * @param executionId 这一轮的编号，命令类回执没有
     * @param outcome 结果
     * @param reasonCode 原因码，没有时为 null
     * @param startedAtNanos 到达时刻（{@link System#nanoTime()}）
     */
    private void auditInbound(InboundMessage message, String executionId, MessageOutcome outcome,
                              String reasonCode, long startedAtNanos) {
        messageAudit.inbound(new MessageAudit.Inbound(executionId, agentId, message.channel(),
                message.chatId(), null,
                message.principal() == null ? null : message.principal().userId(),
                outcome, reasonCode, (System.nanoTime() - startedAtNanos) / 1_000_000L,
                message.direct()));
    }

    /**
     * 标准指标 {@code gen_ai.client.inference.time_to_first_chunk}：首 chunk 的等待时间。
     *
     * <p>名字、单位、桶都按 OTel GenAI 语义约定；标准明确要求「没收到任何 chunk 不上报」，
     * 所以调用点只在 {@code first > 0} 时进来。
     *
     * @param nanos 从开始到首 chunk 的纳秒数
     */
    private void recordTimeToFirstChunk(long nanos) {
        if (meters == null) {
            return;
        }
        DistributionSummary.builder("gen_ai.client.inference.time_to_first_chunk")
                // Timer 的单位固定 "seconds"，标准要 "s"；用 DistributionSummary 才能带对单位。
                .baseUnit("s")
                .serviceLevelObjectives(0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10, 30, 60)
                .tags("gen_ai.operation.name", "chat",
                        "gen_ai.provider.name", providerName)
                .register(meters)
                .record(nanos / 1_000_000_000.0);
    }

    /**
     * 空答计数 {@code claw4j.answer.empty}：模型跑完了，但一个字都没给。
     *
     * <p>它与「工具超限」不是一回事：超限有框架那句兜底文本，用户看得见；空答是**静默**——
     * 用户看到一片空白，日志里那一轮还是 COMPLETED。所以要有一个数字能说出"变多了没有"。
     *
     * <p>判定用 {@code trim()} 后长度为零：只有空白字符的回答对用户与空串没有区别。
     *
     * @param text    这一轮的最终文本，可为 null
     * @param channel 通道标识，可为 null
     */
    private void recordEmptyAnswer(String text, String channel) {
        if (meters == null) {
            return;
        }
        if (text != null && !text.trim().isEmpty()) {
            return;
        }
        Counter.builder("claw4j.answer.empty")
                .description("这一轮的回答 trim 后为空")
                .tags("channel", channel == null ? "unknown" : channel)
                .register(meters)
                .increment();
    }

    /**
     * 交给质量评估。没装评估器就什么都不做——观测关着时这是常态，不是异常。
     *
     * @param question    用户原话
     * @param answer      这一轮的最终回答
     * @param executionId 这一轮的编号（评估要从它取 generation 的 trace/span）
     * @param documents   这一轮注入的检索段落；没有检索时为空列表
     */
    private void evaluateQuality(String question, String answer, String executionId, List<Document> documents) {
        if (quality != null) {
            quality.maybeEvaluate(question, answer, executionId, documents);
        }
    }

    /**
     * 非流式那一轮的检索段落，读 {@link ChatResponse#getMetadata()}。RAG advisor 在 {@code after}
     * 里写进 metadata，这条路上没有「没人调 after」的问题：非流式一定会跑到 after。
     *
     * <p>没开知识库时这个键不存在，返回空列表：那时没有「忠实于什么」可判。
     *
     * @param response 模型响应，可为 null
     * @return 检索段落；没有时为空列表
     */
    private static List<Document> documentsFromMetadata(ChatResponse response) {
        if (response == null || response.getMetadata() == null) {
            return List.of();
        }
        return asDocuments(response.getMetadata().get(RetrievalAugmentationAdvisor.DOCUMENT_CONTEXT));
    }

    /**
     * 流式这一帧的检索段落，读 {@link ChatClientResponse#context()}。
     *
     * <p>为什么流式不能像非流式那样读 metadata：原文是 RAG advisor 在 {@code after} 里写进 metadata 的，
     * 而流式那一路 {@code after} 只在带 finishReason 的帧上被调——上游断流时它永远不跑。context 不同：
     * {@code ChatModelStreamAdvisor} 把整个 request context 复制到每一帧，第一帧就有。
     *
     * @param response 流里的一帧，可为 null
     * @return 检索段落；没有时为空列表（对调用方，「没这个键」与「有键但空」都是没有原文）
     */
    private static List<Document> documentsFromContext(ChatClientResponse response) {
        if (response == null) {
            return List.of();
        }
        return asDocuments(response.context().get(RetrievalAugmentationAdvisor.DOCUMENT_CONTEXT));
    }

    /**
     * 把 context / metadata 里那个值还原成文档列表。
     *
     * @param value 存进去的那个对象，可能是任何东西（键是字符串约定的，没有类型保证）
     * @return 文档列表；不是列表时为空列表
     */
    private static List<Document> asDocuments(Object value) {
        if (!(value instanceof List<?> items)) {
            return List.of();
        }
        return items.stream().filter(Document.class::isInstance).map(Document.class::cast).toList();
    }

    /** 真正的流式那一轮。锁由 {@link #stream} 拿——放在这里就晚了，run 已经开出来了。 */
    private void streamInLane(InboundMessage message, Consumer<OutboundMessage> onChunk) {
        String owner = SessionKeys.ownerOf(message.principal());
        String conversationKey = address.conversationKeyOf(message, owner);
        String sessionId = address.sessionIdOf(message, owner);
        long inboundAt = System.nanoTime();
        SlashCommands.Parsed parsed = commands.parse(message, conversationKey);
        if (parsed.reply().isPresent()) {
            auditInbound(message, null, MessageOutcome.COMPLETED, null, inboundAt);
            // 与"忙"那条同形：一帧正文 + 一帧空文本，调用方靠后者收尾。
            // 正文那一帧不能带 finalChunk：通道看到它只发 done、不发正文（见 AgentPort#stream）。
            onChunk.accept(OutboundMessage.chunk(message.chatId(), parsed.reply().get()));
            onChunk.accept(OutboundMessage.of(message.chatId(), "", null));
            return;
        }
        String executionId = UUID.randomUUID().toString();
        // 账号级额度（ADR-0059）：与非流式同一条规则——撞线就回一句话，不调模型。
        // 流式这边必须发两帧（正文 + 空文本收尾），否则调用方的流永远不结束。
        Optional<String> overQuota = quota == null ? Optional.empty() : quota.refuse(message.principal());
        if (overQuota.isPresent()) {
            auditInbound(message, null, MessageOutcome.COMPLETED, null, inboundAt);
            onChunk.accept(OutboundMessage.chunk(message.chatId(), overQuota.get()));
            onChunk.accept(OutboundMessage.of(message.chatId(), "", null));
            return;
        }
        // 两列都带进审计（ADR-0037 第三批）：去掉段之后 session_key 与 session_id 同值，
        // 仍按两列写——OpenClaw 两列都在（audit-event-store.ts:97-98），而"将来会不会重新分开"
        // 是下一次改形状时的事，读侧不该因为今天的巧合而少一列。
        AuditEvent.Scope auditScope = AuditEvent.Scope.of(executionId, conversationKey, sessionId, agentId,
                message.principal(), message.channel());
        recorder.runStarted(auditScope);
        StringBuilder answer = new StringBuilder();
        // 这一轮流式的最终一帧：汇总 usage 在它上面（ToolCallingAdvisor 的 UsageAccumulator 把
        // 每一轮模型调用的用量累加进最后一帧）。留一个引用是为了收尾时记账（ADR-0059）。
        AtomicReference<ChatResponse> lastResponse = new AtomicReference<>();
            // 流式的出站剥离必须有状态：标记可能被切在两片之间。三种收尾（正常/异常/超时）
            // 都要 flush，否则最后半句永远发不出去（票 02）。
            OutboundText.StreamStripper stripper = new OutboundText.StreamStripper();
                try {
                    // 首字延迟：用户等的是第一个字，不是模型算完。这一段没有 span 覆盖的话，
                    // 「为什么半天才出字」只能靠客户端计时去猜。
                    // 会话与用户直接写上：这一条 span 建在 ChatClient 之前，那时还没人往 baggage 里放。
                    // 名字用 OTel 标准名，与 SessionBaggageSpanProcessor 一致（票 10）。
                    //
                    // 刻意**不** openScope：开了它就会成为 chat_client 的父，而「把用户原话写到根上」
                    // 那一手取的是「当前 span」——父变成它以后，trace 级 input 就落到了 stream 上、
                    // 真正那条 HTTP 根反而是空的。两个都是根下的孩子，各自看各自的。
                    Observation streamObservation = Observation.createNotStarted("claw4j.stream", observations)
                            .highCardinalityKeyValue(SessionBaggageSpanProcessor.SESSION_ID, sessionId)
                            .highCardinalityKeyValue(SessionBaggageSpanProcessor.USER_ID,
                                    message.principal().userId())
                            .start();
                    long streamStartedAt = System.nanoTime();
                    AtomicLong firstChunkAt = new AtomicLong(0L);
                    // 检索原文在这一轮里的落脚点：doOnNext 里写、收尾时读，所以建在 try 外面。
                    // 初值空列表，收尾只看「有没有」——所以「还没见到」与「见到了但没有原文」在这里
                    // 是同一个结果；写入规则是**第一个非空帧胜出**，之后不再覆盖。
                    AtomicReference<List<Document>> retrievedDocuments = new AtomicReference<>(List.of());
                    // 撞上限那句在流式里只是一帧普通正文（票 37）：非流式入口有 cappedText 兜，
                    // 这边没有，于是英文原文既进了 SSE 也进了会话表。命中一次就换成我们的话，
                    // 之后的帧不再转发——超限以后不会再有模型正文，剩下的只是引用脚注。
                    AtomicBoolean capped = new AtomicBoolean(false);
                    try {
                    composer.compose(message, owner, sessionId, conversationKey, parsed.text(), executionId)
                            .stream()
                            // 只订阅一次，且要 ChatClientResponse 而不是 content()：content() 的实现是
                            // 「取文本 + 丢掉空文本帧」，而带 finishReason、正文为空的末帧恰恰是
                            // after() 挂 rag_document_context 的那一帧——原文就丢在这个 filter 上（票 18）。
                            // 同一份 StreamResponseSpec 订阅两次会报 No StreamAdvisors available。
                            .chatClientResponse()
                            // 每一块都带 executionId：调用方可能只收到最后一块，收到中间块的也要能认出同一批
                            .doOnNext(response -> {
                                // 记下最后一帧：汇总 usage 只在它上面，而下面那条空文本早退会把它跳过。
                                if (response.chatResponse() != null) {
                                    lastResponse.set(response.chatResponse());
                                }
                                // 推理跟着帧走：这一帧有就推这一帧。DeepSeek 适配器给的是增量
                                // （源码注释：a streamed reasoning delta is often a single
                                // whitespace or newline token），拼接归页面，这里不攒。
                                // 开关关着时连取都不取——取值本身在别的供应商那边可能有解码成本。
                                if (reasoningVisible && turnEvents != null) {
                                    String thinking = ModelReasoning.of(response.chatResponse());
                                    if (thinking != null) {
                                        turnEvents.emit(message.chatId(), TurnEvent.THINKING_DELTA,
                                                thinking, executionId);
                                    }
                                }
                                // 从 context 取而不是 metadata：两者的差别不在可靠性上（带 finishReason 的那帧
                                // metadata 里也有原文），而在**断流**——after() 不跑，metadata 就没有；
                                // context 由 ChatModelStreamAdvisor 逐帧复制，一帧就在。
                                if (retrievedDocuments.get().isEmpty()) {
                                    retrievedDocuments.set(documentsFromContext(response));
                                }
                                // 停下等审批的那一帧可能没有正文（模型只发了 tool_calls），
                                // 所以它必须在"空正文早退"之前判：否则这一轮对用户就是一片空白，
                                // 编号也从来没露过面。
                                String paused = pausedText(response.chatResponse());
                                if (paused != null) {
                                    if (capped.compareAndSet(false, true)) {
                                        log.debug("流式里停在等审批上，把正文换成审批文案：{}", paused);
                                        answer.append(paused);
                                        String replaced = stripper.feed(paused);
                                        if (!replaced.isEmpty()) {
                                            onChunk.accept(OutboundMessage.chunk(message.chatId(), replaced,
                                                    executionId));
                                        }
                                    }
                                    return;
                                }
                                // textOf 用 null 表示「没有 generation」；这一层要的是「这一帧有没有正文」，
                                // 空串兜底——收尾帧只有 finishReason，那不是没有回答，是没有更多正文。
                                String chunk = Objects.requireNonNullElse(textOf(response.chatResponse()), "");
                                if (chunk.isEmpty()) {
                                    // 防御性的一句：实测这条链上（ToolCallingAdvisor 那层）空文本帧到不了这里，
                                    // 删掉它没有任何用例会红。留着是因为 advisor 链一换就可能来——那时它会
                                    // 变成「每轮多发一条空气泡」，而没人会想到是这里。见票 18 的缺口。
                                    return;
                                }
                                if (firstChunkAt.compareAndSet(0L, System.nanoTime())) {
                                    // 首块时刻要写到 generation 上（Langfuse 的 completion_start_time 用它算
                                    // TTFT），而那条 span 在这一层拿不到，只能靠 executionId 接力。
                                    // 放在「有文字」之后：首帧常常只有 role，按帧打点会报出假的 1ms。
                                    FirstChunkTimes.mark(executionId);
                                }
                                if (capped.get()) {
                                    // 已经换过那句话了：后面的帧是框架追加的尾巴，不再发
                                    return;
                                }
                                if (isCappedSentence(chunk)) {
                                    capped.set(true);
                                    log.debug("流式里撞上工具调用上限，把框架那句换掉：原文={}", chunk);
                                    answer.append(TOOL_CALL_CAPPED);
                                    String replaced = stripper.feed(TOOL_CALL_CAPPED);
                                    if (!replaced.isEmpty()) {
                                        onChunk.accept(OutboundMessage.chunk(message.chatId(), replaced,
                                                executionId));
                                    }
                                    return;
                                }
                                log.debug("出站分块 chatId={} executionId={} chunk={}", message.chatId(), executionId, chunk);
                                answer.append(chunk);
                                String out = stripper.feed(chunk);
                                if (!out.isEmpty()) {
                                    onChunk.accept(OutboundMessage.chunk(message.chatId(), out, executionId));
                                }
                            })
                            .doOnComplete(() -> {
                                String tail = stripper.flush();
                                if (!tail.isEmpty()) {
                                    onChunk.accept(OutboundMessage.chunk(message.chatId(), tail, executionId));
                                }
                                onChunk.accept(OutboundMessage.of(message.chatId(), "", executionId));
                            })
                            .blockLast();
                    }
                    finally {
                        long first = firstChunkAt.get();
                        if (first > 0L) {
                            streamObservation.highCardinalityKeyValue("claw4j.stream.first_chunk_ms",
                                    String.valueOf((first - streamStartedAt) / 1_000_000L));
                            recordTimeToFirstChunk(first - streamStartedAt);
                        }
                        streamObservation.stop();
                        // 出门再扣（ADR-0059）。放在 finally 里：断流的那一轮也已经烧掉了 token，
                        // 不记的话额度只在"答完整的"那些轮里涨，最费钱的失败反而免费。
                        // 一帧都没到（连不上、认证失败）时 lastResponse 为 null，此时不记、也不算
                        // 「拿不到 usage」——那一轮根本没有响应可谈。
                        if (quota != null && lastResponse.get() != null) {
                            quota.charge(message.principal(), lastResponse.get());
                        }
                    }
                    recordEmptyAnswer(answer.toString(), message.channel());
                    // 原文从每一帧的 context 里取，所以流式也能判忠实度（票 18）。
                    evaluateQuality(parsed.text(), answer.toString(), executionId, retrievedDocuments.get());
                    recorder.closeTurn(auditScope, answer.toString(),
                            TurnRecorder.pushTargetOf(TurnRecorder.addressOf(message), message),
                            message.notifyPolicy());
                    auditInbound(message, executionId, MessageOutcome.COMPLETED, null, inboundAt);
                } catch (RuntimeException | Error failure) {
                    // 入站这一行只分完成/失败两种：取消与超时的细分在 run 那一行上（RunOutcome）。
                    auditInbound(message, executionId, MessageOutcome.FAILED, null, inboundAt);
                    // 断流也要把暂存的那截吐出来，否则用户看到"话说到一半没了"。
                    // 发不出去就算了：原始失败更重要，别被它盖掉。
                    try {
                        String tail = stripper.flush();
                        if (!tail.isEmpty()) {
                            onChunk.accept(OutboundMessage.chunk(message.chatId(), tail, executionId));
                        }
                    } catch (RuntimeException ignored) {
                        log.debug("断流时暂存的那截没发出去：chatId={} executionId={}", message.chatId(), executionId);
                    }
                    RunOutcome outcome = RunOutcome.of(failure);
                    recorder.runFinished(auditScope, outcome.status(), outcome.errorCode());
                    throw failure;
                }
    }

    /**
     * 占一个全局并发位（ADR-0059）。
     *
     * <p>拿位在会话锁<b>之外</b>：先拿全局位、再进锁。反过来的话，一群人在会话锁上排队时会把
     * 全局位占满，等于把"排队"变成了"占坑"——锁上那几位一时半会儿不会还。
     *
     * @return true 表示可以开跑；false 表示满了，调用方回一句"有点忙"
     */
    private boolean enterSlots() {
        return slots == null || slots.tryEnter();
    }

    /** 还位子。只有 {@link #enterSlots()} 返回 true 的那一次才会走到这里（其余路径都提前 return）。 */
    private void leaveSlots() {
        if (slots != null) {
            slots.exit();
        }
    }

    /**
     * 这一轮在它所在对话的锁里跑（ADR-0026 决定二）。
     *
     * <p>为什么必须串行：会话记忆在 {@code before} 读、在 {@code after} 写。两条消息并发时，第二条
     * 拼提示词的那一刻第一条的答案还没落库，上下文里有问题、没有答案。这种失败看起来像模型偶尔
     * 忘事，不会有人想到根因是并发。
     *
     * <p>拿不到就回一句话，不抛：已经 ACK 的消息没有任何回音，用户只会以为机器人坏了。也不重试、
     * 不排队到磁盘——单实例是既定形态（ADR-0009），跨进程的队列属于 A12。
     *
     * @param message 入站消息
     * @param work 要跑的这一轮
     * @return 这一轮的结果；拿不到锁时是一句忙的回复，{@code executionId} 为 null
     */
    private Turn inLane(InboundMessage message, Supplier<Turn> work) {
        if (lane == null) {
            return work.get();
        }
        String key = ConversationLane.addressOf(
                address.conversationKeyOf(message, SessionKeys.ownerOf(message.principal())));
        try {
            return lane.run(key, work);
        } catch (LaneBusyException busy) {
            log.warn("这段对话还在处理上一句，这一句没等到：chatId={}", message.chatId());
            return new Turn(null, ConversationLane.BUSY_REPLY);
        }
    }

    /**
     * 撞上工具调用上限时交给用户的那句话。
     *
     * <p>它是止损，不是额度（ADR-0027 决定五）：OpenClaw 用 {@code agents.defaults.timeoutSeconds}
     * 给整轮一个期限，这里没有 per-turn 超时，所以需要一个更早的止损点。它不改任何持久状态——额度是
     * 目标的 token budget，而「这一轮绕了太多次」跟「这件事花超了」是两件事：前者要收手，后者要人决定
     * 加不加预算。
     *
     * <p>为什么在这里换掉那句话：上限由 Spring AI 的工具循环执行
     * （{@code ToolCallLimitBehavior.THROW}），它把超限变成一代回答，话是框架的英文原话。这里是唯一
     * 既知道「这是一次回答」又知道「它撞的是哪条线」的地方，换掉比让用户去读一句框架内部的话合适。
     *
     * <p><b>三条判定，按顺序试，命中哪条打进 debug 日志</b>（票 33）：只看 {@code finishReason}
     * 实测不够——上线后用户拿到的仍是框架那句英文，说明超限那一代回答的元数据在某条链路上没回来。
     * 于是补两条：框架只在超限时挂 {@code METADATA_PARTIAL_TOOL_RESPONSES}，以及它
     * {@code ToolCallLimits.check} 生成的那两句原文。第三条是文本匹配，本就脆弱（框架改措辞即失效），
     * 单独留一条日志是为了下次能从「命中的是哪条」看出该删哪条，而不是靠猜。
     *
     * @param response 模型响应，可为 null
     * @return 回答文本；撞上限时换成 {@link #TOOL_CALL_CAPPED}
     */
    private static String cappedText(ChatResponse response) {
        // 先看"停在等审批"：2.1 的暂停分支不改正文，也不调用任何 build*，
        // 编号只在元数据里（见 pausedText）。它与撞上限是两条不同的收尾。
        String paused = pausedText(response);
        if (paused != null) {
            return paused;
        }
        String text = textOf(response);
        String hit = cappedBy(response, text);
        if (hit == null) {
            return text;
        }
        log.debug("撞上工具调用上限（判定依据 {}），把框架那句换掉：原文={}", hit, text);
        return TOOL_CALL_CAPPED;
    }

    /**
     * 这一轮是不是停在「等人批」上；是的话返回该给用户看的那句话。
     *
     * <p>2.1 的 {@code ToolCallingAdvisor} 接住 {@code ApprovalPendingStop} 之后，把这一轮做成
     * 一次普通响应：正文保持模型原来的输出（常常是空的），只在元数据
     * {@code spring.ai.tool-calls-awaiting-decision} 里写下那几个 key。我们的编号就编在 key 上
     * （{@link ApprovalPendingStop#KEY_PREFIX}），所以这里认前缀、取编号、换成固定文案。
     *
     * @param response 模型响应，可为 null
     * @return 面向用户的文本；不是暂停时为 null
     */
    private static String pausedText(ChatResponse response) {
        if (response == null) {
            return null;
        }
        for (String key : ToolCallDecisions.awaitingDecision(response)) {
            String approvalId = ApprovalPendingStop.approvalIdOf(key);
            if (approvalId != null) {
                log.debug("这一轮停在等审批上：编号 {}", approvalId);
                return ApprovalPendingStop.text(approvalId);
            }
        }
        return null;
    }

    /**
     * 这一帧是不是框架那句「撞上限」原文。
     *
     * <p>用与非流式入口同一个特征（{@link #CAPPED_MESSAGE_MARK}），两处一起失效、一起改：
     * 分头写两份判据，改框架措辞时只会改掉其中一份，另一份继续漏。
     *
     * @param chunk 一帧正文
     * @return 命中时为 {@code true}
     */
    private static boolean isCappedSentence(String chunk) {
        return chunk != null && chunk.toLowerCase(Locale.ROOT).contains(CAPPED_MESSAGE_MARK);
    }

    /**
     * 这一代回答是不是「超限」那一代。
     *
     * @param response 模型响应，可为 null
     * @param text 已取出的文本，可为 null
     * @return 命中的判定名；不是超限时为 null
     */
    private static String cappedBy(ChatResponse response, String text) {
        if (response == null || response.getResult() == null) {
            return null;
        }
        ChatGenerationMetadata metadata = response.getResult().getMetadata();
        if (metadata != null) {
            if (ToolCallLimitExceededException.FINISH_REASON.equals(metadata.getFinishReason())) {
                return "finishReason";
            }
            if (metadata.get(ToolCallLimitExceededException.METADATA_PARTIAL_TOOL_RESPONSES) != null) {
                return "partialToolResponses";
            }
        }
        return text != null && text.toLowerCase(Locale.ROOT).contains(CAPPED_MESSAGE_MARK)
                ? "message" : null;
    }

    /**
     * 回答文本。没有 generation 时是 null，而不是造一个空串去冒充「模型说了话」。
     *
     * @param response 模型响应，可为 null
     * @return 回答文本；拿不到时为 null
     */
    private static String textOf(ChatResponse response) {
        if (response == null || response.getResult() == null || response.getResult().getOutput() == null) {
            return null;
        }
        return response.getResult().getOutput().getText();
    }
}
