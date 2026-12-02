package io.github.claw4j.agent;

import io.github.claw4j.governance.audit.AuditEvent;

import java.util.HashMap;

import org.springframework.ai.chat.client.advisor.api.AdvisorChain;
import org.springframework.ai.chat.client.advisor.api.BaseAdvisor;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import io.github.claw4j.observability.quality.QualityEvaluation;
import reactor.core.publisher.Flux;

import io.github.claw4j.agent.turn.ChatClientAgentPort;
import io.github.claw4j.governance.audit.ToolCallAudit;
import io.github.claw4j.observability.LlmContentObservationHandler;
import io.github.claw4j.agent.observability.MeteredToolCallback;
import io.github.claw4j.observability.ObservabilityProperties;
import io.github.claw4j.observability.SessionBaggageSpanProcessor;
import io.github.claw4j.observability.ObservabilityAutoConfiguration;
import io.github.claw4j.agent.turn.TaskLauncher;
import io.github.claw4j.governance.approval.ApprovalRequiredTools;
import io.github.claw4j.agent.schedule.ScheduleAuthorization;
import io.github.claw4j.agent.schedule.ScheduleProperties;
import io.github.claw4j.agent.schedule.ScheduleScanner;
import io.github.claw4j.agent.schedule.ScheduleStore;
import io.github.claw4j.domain.ContextKeys;
import io.github.claw4j.domain.NotifyPolicy;
import io.github.claw4j.domain.port.InboundMessage;
import io.github.claw4j.domain.port.OutboundDelivery;
import io.github.claw4j.domain.principal.Principal;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.handler.DefaultTracingObservationHandler;
import io.micrometer.tracing.otel.bridge.OtelBaggageManager;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.EventData;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import io.opentelemetry.sdk.trace.samplers.Sampler;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.observation.ChatClientObservationContext;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springaicommunity.agent.tools.ToolCallListener;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.execution.ToolExecutionException;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 可观测：一次提问花掉多少 token、工具被调了几次、谁被拒了、定时任务到点跑了几次。
 *
 * <p>这里用 {@link SimpleMeterRegistry} 而不是 mock：它就在内存里，读计数器的值和生产的
 * 读数路径完全相同。抓 mock 的调用参数只能证明"代码执行到了那一行"，
 * 证明不了"那个数是对的"——而这个功能存在的全部意义就是把数算对。
 *
 * <p>定时任务那一组（P04）读的也是计数器，但它还要断言扫描器做了什么决定，所以那里对
 * {@link ScheduleStore} 用的是替身；库上的那一半不在这个文件里，认领只跑一次、重启不丢时间点
 * 由 app 的 {@code ScheduleFlowTest} 用真库验。
 */
class ObservabilityTest {

    /** 每天九点（Asia/Shanghai）。 */
    private static final String DAILY_NINE = "0 0 9 * * *";

    private static final String DUE_ID = "s-1";

    /** 任务声明会用到的工具。它的权限是"读 sales_order"，用来验"权限被收回"那一档。 */
    private static final String TOOL = "querySales";

    /** 要人批的工具名单：这个文件里一律为空，除了那条专门验"要人批就不能定时跑"的用例。 */
    private final ApprovalRequiredTools noApprovals = ApprovalRequiredTools.none();

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();


    // ---- 用量记账（本文件不重复验）----
    //
    // 这一组原先有 5 条：prompt/completion 分开记、流式只认末帧、末帧前的空块跳过、
    // 拿不到 usage 不记、失败不记 token。它们验的是 MeteredChatModel（模型层的账本），
    // 而 agent 这一侧的职责是「把 span 上的数转成标准指标名」，那件事由 GenAiMetricsTest 钉着。
    // 2026-11-30 删掉这 5 条：4 条与 MeteredChatModelTest 逐字同名，第 5 条（空块跳过）
    // 搬进了那个文件——留在两处只会让「改一处、另一处还绿着」。

    /**
     * 票 18：流式这一轮也要把检索原文交给评估。
     *
     * <p>钉的是「原文从哪来」：{@code RetrievalAugmentationAdvisor.before()} 把
     * {@code rag_document_context} 放进 request context，{@code ChatModelStreamAdvisor} 再把这份
     * context 复制到每一帧的 {@code ChatClientResponse} 上，所以流式读 {@code context()} 就有。
     *
     * <p>两种流写在一条用例里：正常收尾（末帧带 finishReason）与上游正常结束但一个 finishReason
     * 帧都没给。后者是读 context 的理由——那种流里 {@code after()} 不跑，metadata 上没有原文，
     * 改读 metadata 时正是它红（前一个场景不会红：那一帧的 metadata 里确实有）。
     */
    @Test
    @DisplayName("流式这一轮把检索原文交给评估，没有 finishReason 帧时也不丢（票 18）")
    void streamingTurnHandsRetrievedDocumentsToEvaluation() {
        Document policy = new Document("退款政策第 3 条：七天无理由退货");

        CapturingQuality withFinish = new CapturingQuality();
        port(clientOf(new FixedChatModel(prompt -> answerOf("七天无理由"),
                        prompt -> Flux.just(answerOf("七天无理由"), finishedFrame())),
                        policy), withFinish)
                .stream(new InboundMessage(new Principal("u-1"), "chat-1", "退款政策第 3 条说什么"), chunk -> { });

        assertThat(withFinish.documents).extracting(Document::getText)
                .as("没有原文，忠实度这一步根本不会跑：这是流式只判相关性的根因")
                .containsExactly("退款政策第 3 条：七天无理由退货");

        CapturingQuality afterBreak = new CapturingQuality();
        port(clientOf(new FixedChatModel(prompt -> answerOf("七天无理由"),
                        prompt -> Flux.just(answerOf("七天无理由"))),
                        policy), afterBreak)
                .stream(new InboundMessage(new Principal("u-1"), "chat-2", "退款政策第 3 条说什么"), chunk -> { });

        assertThat(afterBreak.documents).extracting(Document::getText)
                .as("改读 ChatResponse.metadata 的话这里必红：after() 只在带 finishReason 的帧上跑")
                .containsExactly("退款政策第 3 条：七天无理由退货");
    }

    /**
     * 非流式那一轮走的是另一条读法：{@code ChatResponse.metadata}。
     *
     * <p>它成立的前提是这条路上一定有 {@code after()}（非流式必然跑到），而流式只在带 finishReason
     * 的帧上才有。这条用例是这个前提的守门人：哪天非流式那头不再跑 after，忠实度会静默不跑，
     * 只有这里会红。
     */
    @Test
    @DisplayName("非流式这一轮也从 metadata 把检索原文交给评估（票 18）")
    void nonStreamingTurnHandsRetrievedDocumentsToEvaluation() {
        CapturingQuality quality = new CapturingQuality();
        ChatClientAgentPort port = port(clientOf(new FixedChatModel(prompt -> answerOf("七天无理由")),
                        new Document("退款政策第 3 条：七天无理由退货")),
                quality);

        port.reply(new InboundMessage(new Principal("u-1"), "chat-1", "退款政策第 3 条说什么"));

        assertThat(quality.documents).extracting(Document::getText)
                .as("非流式读 metadata；这条红了说明聚合/重建那一步已经渗到这条路上了")
                .containsExactly("退款政策第 3 条：七天无理由退货");
    }

    /**
     * 一台把原文既放进 request context、又（在 after 里）写进 metadata 的客户端——
     * 替身 RAG，真那个 advisor 做的就是这两手。流式读前者、非流式读后者。
     */
    private static ChatClient clientOf(ChatModel model, Document document) {
        return ChatClient.builder(model, ObservationRegistry.NOOP, null, null)
                .defaultAdvisors(new RetrievedContextAdvisor(List.of(document)))
                .build();
    }

    private static ChatClientAgentPort port(ChatClient client, QualityEvaluation quality) {
        // 不装审计：本用例只看「交给评估的那份原文」，审计在 ChatPipelineTest 那边钉着。
        return ChatClientAgentPort.builder(client)
                .quality(quality)
                .build();
    }

    private static ChatResponse answerOf(String text) {
        return ChatResponse.builder()
                .generations(List.of(new Generation(new AssistantMessage(text))))
                .build();
    }

    /** 只带 finishReason、正文为空的末帧——真实流的收尾帧长这样。 */
    private static ChatResponse finishedFrame() {
        return ChatResponse.builder()
                .generations(List.of(new Generation(new AssistantMessage(""),
                        ChatGenerationMetadata.builder().finishReason("stop").build())))
                .build();
    }

    private static final class RetrievedContextAdvisor implements BaseAdvisor {

        private final List<Document> documents;

        private RetrievedContextAdvisor(List<Document> documents) {
            this.documents = documents;
        }

        @Override
        public ChatClientRequest before(ChatClientRequest request, AdvisorChain chain) {
            Map<String, Object> context = new HashMap<>(request.context());
            context.put(RetrievalAugmentationAdvisor.DOCUMENT_CONTEXT, documents);
            return request.mutate().context(context).build();
        }

        @Override
        public ChatClientResponse after(ChatClientResponse response, AdvisorChain chain) {
            // 真那个 advisor 在 after() 里把原文抄进 ChatResponse.metadata（只在带 finishReason
            // 的帧上才会被调）。照着做，是为了让「从 metadata 读」这条错路也被如实模拟。
            ChatResponse.Builder chat = response.chatResponse() == null
                    ? ChatResponse.builder()
                    : ChatResponse.builder().from(response.chatResponse());
            chat.metadata(RetrievalAugmentationAdvisor.DOCUMENT_CONTEXT, documents);
            return ChatClientResponse.builder()
                    .chatResponse(chat.build())
                    .context(response.context())
                    .build();
        }

        @Override
        public int getOrder() {
            return 0;
        }
    }

    /** 只接住「这一轮交了什么给评估」，不真去判。 */
    private static final class CapturingQuality extends QualityEvaluation {

        private volatile List<Document> documents = List.of();

        private CapturingQuality() {
            super(ObservabilityProperties.Quality.disabled(), null, null, List.of(), null);
        }

        @Override
        public void maybeEvaluate(String query, String answer, String executionId, List<Document> documents) {
            this.documents = documents == null ? List.of() : List.copyOf(documents);
        }
    }

    @Test
    @DisplayName("工具成功与失败分别计数，按工具名分开")
    void countsToolCallsPerTool() {
        MeteredToolCallback failing = new MeteredToolCallback(new RecordingTool("querySales", "128400") {
            @Override
            public String call(String toolInput) {
                throw new IllegalStateException("库挂了");
            }
        }, registry);
        MeteredToolCallback succeeding = new MeteredToolCallback(new RecordingTool("querySales", "128400"), registry);

        assertThatThrownBy(() -> failing.call("{}")).isInstanceOf(IllegalStateException.class);
        succeeding.call("{}");
        succeeding.call("{}");

        assertThat(counter("claw4j.tool.calls", "tool", "querySales", "outcome", "ok")).isEqualTo(2);
        assertThat(counter("claw4j.tool.calls", "tool", "querySales", "outcome", "error")).isEqualTo(1);
    }

    // ---- trace：一条 run 连到它的每个 step（P14） ----
    //
    // 这一组用的是真的 OTel provider 加 SimpleSpanProcessor（同步导出），不是替身：
    // 父子关系是 OTel 的 Context 给的，用替身验「我传了父 id」只能证明代码执行到那一行，
    // 证明不了层级真的成立。收 span 的 exporter 是几十行的假货，它只把 SpanData 收进列表。

    /** 收下来的 span。SimpleSpanProcessor 是同步的：end() 一返回，它就已经在这里了。 */

    @Test
    @DisplayName("工具事件带 agent 归属与通道：从工具上下文读，读不到落 unknown（ADR-0037 票 01）")
    void toolAuditCarriesAgentId() {
        List<AuditEvent> events = new ArrayList<>();
        MeteredToolCallback metered = new MeteredToolCallback(new RecordingTool("querySales", "128400"),
                null, new ToolCallAudit(events::add));
        metered.call("{\"region\":\"east\"}",
                new ToolContext(Map.of(
                        ContextKeys.EXECUTION_ID, "run-1",
                        ContextKeys.AGENT_ID, "ops",
                        ContextKeys.CHANNEL, "feishu",
                        ChatMemory.CONVERSATION_ID, "claw4j:user:u-1:feishu:chat-1")));

        assertThat(events).hasSize(2);
        assertThat(events).allSatisfy(event -> {
            assertThat(event.scope().agentId()).as("这条是 ops 干的").isEqualTo("ops");
            assertThat(event.scope().channel()).as("通道也读得到").isEqualTo("feishu");
        });

        // 上下文里没有这把键（老部署、裁剪链路）：仍然写，落 unknown——空着的话
        // 「这条是哪个 agent 干的」在多 agent 部署里永远答不了。
        events.clear();
        metered.call("{\"region\":\"east\"}",
                new ToolContext(Map.of(ContextKeys.EXECUTION_ID, "run-2")));
        assertThat(events).allSatisfy(event ->
                assertThat(event.scope().agentId()).isEqualTo(AuditEvent.Scope.UNKNOWN_AGENT));
    }

    // ---- 工具观测接缝（票 02：库的 ToolCallListener）----

    @Test
    @DisplayName("有观测器时每次真实调用都过一遍：名字与入参原样到它手上")
    void listenerSeesEveryExecutedToolCall() {
        List<String> seen = new ArrayList<>();
        ToolCallListener listener = new ToolCallListener() {
            @Override
            public Object beforeCall(String toolName, String toolInput) {
                seen.add(toolName + " " + toolInput);
                return null;
            }
        };

        List<ToolCallback> observed = AgentAutoConfiguration.withListener(
                List.of(new RecordingTool("querySales", "128400")), listener);
        String result = observed.get(0).call("{\"region\":\"east\"}");

        assertThat(result).isEqualTo("128400");
        assertThat(seen).containsExactly("querySales {\"region\":\"east\"}");
    }

    @Test
    @DisplayName("没有观测器时清单还是原来那些对象：多一层对象就是多一层要维护的东西")
    void noListenerBeanLeavesTheToolListUntouched() {
        List<ToolCallback> tools = List.of(new RecordingTool("querySales", "128400"));

        assertThat(AgentAutoConfiguration.withListener(tools, null)).isSameAs(tools);
    }

    @Test
    @DisplayName("套上之后工具定义一个字都不变：schema 变了模型就调不动它")
    void listenerKeepsTheToolDefinitionIntact() {
        ToolCallback original = new RecordingTool("querySales", "128400");
        ToolCallback observed = AgentAutoConfiguration.withListener(
                List.of(original), new ToolCallListener() {
                }).get(0);

        assertThat(observed.getToolDefinition().name())
                .isEqualTo(original.getToolDefinition().name());
        assertThat(observed.getToolDefinition().inputSchema())
                .isEqualTo(original.getToolDefinition().inputSchema());
        assertThat(observed.getToolMetadata().returnDirect())
                .isEqualTo(original.getToolMetadata().returnDirect());
    }

    @Test
    @DisplayName("包装层不改异常类型：ToolExecutionException 原样穿过，工具错误只记一次")
    void wrapperPreservesToolExecutionException() {
        ToolDefinition definition = ToolDefinition.builder()
                .name("lookup")
                .description("参数会坏的工具")
                .inputSchema("{\"type\":\"object\"}")
                .build();
        ToolCallback failing = new ToolCallback() {

            @Override
            public ToolDefinition getToolDefinition() {
                return definition;
            }

            @Override
            public String call(String toolInput) {
                // 这就是模型交坏 JSON 之后，框架那一层应当看到的异常类型
                throw new ToolExecutionException(definition,
                        new tools.jackson.core.exc.StreamReadException("Unexpected character ('专')"));
            }
        };

        ToolCallback wrapped = new MeteredToolCallback(failing, registry);

        assertThatThrownBy(() -> wrapped.call("{\"text\":\"x\"专}"))
                .as("换成别的类型，框架的处理器就接不到了，坏参数又变成整轮失败")
                .isInstanceOf(ToolExecutionException.class);
        assertThat(registry.get(MeteredToolCallback.TOOL_CALLS)
                .tag("tool", "lookup")
                .tag("outcome", "error")
                // 失败原因也是标签的一部分（ADR-0058 票 02）：断言要连它一起给，否则拿到的是另一条序列
                .tag("reason", "tool_failed")
                .counter()
                .count())
                .as("工具错误在这里记一次，模型调用指标那边不该再记一次")
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("失败时观测器看得见，但异常照旧抛给框架的处理器")
    void listenerObservesFailureWithoutSwallowingIt() {
        List<String> failures = new ArrayList<>();
        ToolCallListener listener = new ToolCallListener() {
            @Override
            public String onError(Object context, String toolName, String toolInput,
                                  RuntimeException exception) {
                failures.add(toolName + " " + exception.getClass().getSimpleName());
                // 返回 null = 不接管。返回一句话就成了第二处「错误策略」，
                // 而框架的 DefaultToolExecutionExceptionProcessor 已经在做那件事。
                return null;
            }
        };
        ToolCallback failing = new ToolCallback() {

            private final ToolDefinition definition = ToolDefinition.builder()
                    .name("querySales")
                    .description("会失败的工具")
                    .inputSchema("{\"type\":\"object\"}")
                    .build();

            @Override
            public ToolDefinition getToolDefinition() {
                return definition;
            }

            @Override
            public String call(String toolInput) {
                throw new IllegalStateException("库连不上");
            }
        };

        ToolCallback observed = AgentAutoConfiguration.withListener(List.of(failing), listener).get(0);

        assertThatThrownBy(() -> observed.call("{}"))
                .as("观测不改变控制流：吞掉就等于在框架之外另开一处错误策略")
                .isInstanceOf(IllegalStateException.class);
        assertThat(failures).containsExactly("querySales IllegalStateException");
    }

    @Test
    @DisplayName("默认不导：没开观测时容器里没有 provider；开了却既没端点也没控制台，也一个都不建（P14 / 票 01）")
    void tracingIsOffUntilAnEndpointIsConfigured() {
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ObservabilityAutoConfiguration.class))
                .run(context -> {
                    assertThat(context).doesNotHaveBean(SdkTracerProvider.class);
                });

        // 控制台出口默认开，所以这一段必须显式关掉它：这里要守的仍是「一个出口都没有就不建
        // provider」，而不是「没配端点就不建」——后者在票 01 之后已经不成立。
        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ObservabilityAutoConfiguration.class))
                .withPropertyValues("claw4j.observability.enabled=true",
                        "claw4j.observability.console-spans=false")
                .run(context -> {
                    assertThat(context)
                            .as("开着却没有任何出口：不造 provider，于是也不会有出站请求")
                            .doesNotHaveBean(SdkTracerProvider.class);
                });

        new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(ObservabilityAutoConfiguration.class))
                .withPropertyValues("claw4j.observability.enabled=true",
                        "claw4j.observability.endpoint=http://localhost:4318")
                .run(context -> {
                    assertThat(context).hasSingleBean(SdkTracerProvider.class);
                });
    }

    @Test
    @DisplayName("Langfuse 属性：关着一个都不加；开着 generation 带类型与提示词（票 09）")
    void langfuseAttributesOnlyWhenEnabled() {
        SpanData off = spanNamed(chatUnderRoot(false), "chat deepseek-chat");
        List<String> offKeys = off.getAttributes().asMap().keySet().stream()
                .map(AttributeKey::getKey)
                .toList();
        assertThat(offKeys)
                .as("关着 Langfuse 时不该出现任何 langfuse.* 键——那些是给另一套后端看的")
                .noneMatch(key -> key.startsWith("langfuse."));

        SpanData generation = spanNamed(chatUnderRoot(true), "chat deepseek-chat");
        assertThat(stringAttribute(generation, "langfuse.observation.type"))
                .as("不给类型，Langfuse 会把它当普通 span，不是一次模型调用")
                .isEqualTo("generation");
        assertThat(stringAttribute(generation, "langfuse.observation.input"))
                .as("generation 的 input 是真正发出去的那份提示词")
                .contains("[USER] 上周成交额多少");
        assertThat(stringAttribute(generation, "langfuse.observation.output"))
                .as("不给 output，Langfuse 里这一条就是空回答")
                .isEqualTo("答");

        SpanData tool = spanNamed(chatUnderRoot(true), "execute_tool demo_now");
        assertThat(stringAttribute(tool, "langfuse.observation.type")).isEqualTo("tool");
        assertThat(stringAttribute(tool, "langfuse.observation.input"))
                .as("TOOL 的 input 是入参。第一版漏了这一行，端到端才看出来")
                .isEqualTo("{\"unit\":\"ms\"}");
        assertThat(stringAttribute(tool, "langfuse.observation.output")).isEqualTo("子进程 16753 报时");

        List<SpanData> spans = chatUnderRoot(true);
        assertThat(stringAttribute(spanNamed(spans, "execute_tool demo_now"), "session.id"))
                .as("工具那一层也要带会话：靠 baggage 拷到每一条新 span，不是逐层手写（票 10）")
                .isEqualTo("conv-1");
        assertThat(stringAttribute(spanNamed(spans, "chat deepseek-chat"), "user.id"))
                .as("模型调用那一层同样要带用户")
                .isEqualTo("u-1");
    }

    @Test
    @DisplayName("用户原话与答案落在根 span 上；会话与用户用 OTel 标准名（票 09 / 票 10）")
    void queryAndAnswerLandOnRootSpan() {
        SpanData root = spanNamed(chatUnderRoot(true), "http.server.requests");
        assertThat(stringAttribute(root, "langfuse.observation.input"))
                .as("根上是这一问，不是拼完的提示词")
                .isEqualTo("上周成交额多少");
        assertThat(stringAttribute(root, "langfuse.observation.output"))
                .as("根上是最终答案")
                .isEqualTo("答");
        assertThat(stringAttribute(root, "session.id"))
                .as("会话键用 OTel 标准名，不用后端的私有键；Langfuse 对两组都认（票 10）")
                .isEqualTo("conv-1");
        assertThat(stringAttribute(root, "user.id")).isEqualTo("u-1");
    }

    /**
     * 跑一遍「根 span → ChatClient → ChatModel」，把导出的 span 收回来。
     *
     * <p>层级是刻意的：根用 {@code http.server.requests}，因为生产里的根就是 Boot 的 HTTP span，
     * 而 Langfuse 的 trace 级 input/output 只从根读——把 ChatClient 当根会把那个坑测没。
     *
     * @param langfuse 要不要按「Langfuse 出口开着」装配 handler
     * @return 导出的 span，按结束顺序
     */
    private static List<SpanData> chatUnderRoot(boolean langfuse) {
        List<SpanData> captured = new CopyOnWriteArrayList<>();
        SdkTracerProvider provider = SdkTracerProvider.builder()
                .setSampler(Sampler.alwaysOn())
                // 每一条 span 的会话/用户靠它拷进来（票 10）；少了它，只有显式写的那两层有。
                .addSpanProcessor(new SessionBaggageSpanProcessor())
                .addSpanProcessor(SimpleSpanProcessor.create(new SpanExporter() {

                    @Override
                    public CompletableResultCode export(Collection<SpanData> spans) {
                        captured.addAll(spans);
                        return CompletableResultCode.ofSuccess();
                    }

                    @Override
                    public CompletableResultCode flush() {
                        return CompletableResultCode.ofSuccess();
                    }

                    @Override
                    public CompletableResultCode shutdown() {
                        return CompletableResultCode.ofSuccess();
                    }
                }))
                .build();
        OtelCurrentTraceContext traceContext = new OtelCurrentTraceContext();
        io.micrometer.tracing.Tracer tracer = new OtelTracer(provider.get("io.github.claw4j"),
                traceContext, event -> {
                }, new OtelBaggageManager(traceContext, List.of(), List.of()));
        ObservationRegistry registry = ObservationRegistry.create();
        registry.observationConfig()
                .observationHandler(new DefaultTracingObservationHandler(tracer))
                .observationHandler(new LlmContentObservationHandler(tracer, null, true, langfuse,
                        ObservabilityProperties.defaults(), () -> null));

        Prompt prompt = new Prompt(List.of(new UserMessage("上周成交额多少")));
        ChatClientRequest request = new ChatClientRequest(prompt, Map.of(
                ChatMemory.CONVERSATION_ID, "conv-1",
                ContextKeys.PRINCIPAL, new Principal("u-1")));
        ChatClientObservationContext client = ChatClientObservationContext.builder()
                .request(request)
                .advisors(List.of())
                .build();
        ChatModelObservationContext model = ChatModelObservationContext.builder()
                .prompt(prompt)
                .provider("deepseek")
                .build();

        Observation root = Observation.createNotStarted("http.server.requests", registry);
        root.start();
        try (Observation.Scope ignored = root.openScope()) {
            Observation call = Observation.createNotStarted("chat_client",
                    (Supplier<ChatClientObservationContext>) () -> client, registry);
            call.start();
            try (Observation.Scope clientScope = call.openScope()) {
                Observation turn = Observation.createNotStarted("chat deepseek-chat",
                        (Supplier<ChatModelObservationContext>) () -> model, registry);
                turn.start();
                try (Observation.Scope turnScope = turn.openScope()) {
                    model.setResponse(withUsage(10, 5));
                }
                finally {
                    turn.stop();
                }
                // 一次工具调用也走同一棵树：Langfuse 那边它该是 TOOL，入参与返回各占一格。
                // 不加这一段，工具那层的映射就只有手工验收能发现漏——第一版确实漏了入参。
                ToolCallingObservationContext toolContext = ToolCallingObservationContext.builder()
                        .toolDefinition(ToolDefinition.builder()
                                .name("demo_now")
                                .description("报一次时间戳")
                                .inputSchema("{\"type\":\"object\"}")
                                .build())
                        .toolCallId("call_lf")
                        .toolCallArguments("{\"unit\":\"ms\"}")
                        .toolCallResult("子进程 16753 报时")
                        .build();
                Observation tool = Observation.createNotStarted("execute_tool demo_now",
                        (Supplier<ToolCallingObservationContext>) () -> toolContext, registry);
                tool.start();
                tool.openScope().close();
                tool.stop();
                client.setResponse(new ChatClientResponse(withUsage(10, 5), Map.of()));
            }
            finally {
                call.stop();
            }
        }
        finally {
            root.stop();
        }
        provider.forceFlush().join(5, java.util.concurrent.TimeUnit.SECONDS);
        provider.close();
        return captured;
    }

    /** 按名字取一段 span。拿不到就是装配没生效，直接失败比空指针好读。 */
    private static SpanData spanNamed(List<SpanData> spans, String name) {
        return spans.stream()
                .filter(span -> span.getName().equals(name))
                .findFirst()
                .orElseThrow(() -> new AssertionError("没有这名 span：" + name + "，实收 "
                        + spans.stream().map(SpanData::getName).toList()));
    }

    /** span 上一个字符串属性；没有时返回 null。 */
    private static String stringAttribute(SpanData span, String key) {
        return span.getAttributes().get(AttributeKey.stringKey(key));
    }

    // ---- 定时任务到点跑不跑（P04） ----
    //
    // 这一组要断言的是「跑了几次、失败几次、停用几次」，它属于这个文件一直在管的那件事：计量。
    // 库上的那一半不在这里，认领只跑一次、重启不丢时间点由 app 的 ScheduleFlowTest 用真库验；
    // 这里用替身，因此只断言扫描器做了什么决定，不假装能证明 SQL 对不对。

    @Test
    @DisplayName("到点跑成：推进下一次时间点，并且问的是任务主人、带的是静默档")
    void aFiredTaskAdvancesItsNextRunAndCounts() {
        ScheduleStore store = mock(ScheduleStore.class);
        when(store.claim(anyInt(), any())).thenReturn(List.of(due(ObservabilityTest.DAILY_NINE)));
        List<InboundMessage> asked = new ArrayList<>();
        TaskLauncher launcher = message -> {
            asked.add(message);
            return Optional.of("上周华东 128400");
        };

        scanner(store, launcher, List.of()).scan();

        verify(store).settle(eq(DUE_ID), any(Instant.class));
        assertThat(asked).hasSize(1);
        assertThat(asked.getFirst().text()).isEqualTo("报一次成交额");
        assertThat(asked.getFirst().principal().userId()).isEqualTo("u-1");
        assertThat(asked.getFirst().channel()).isEqualTo("feishu");
        assertThat(asked.getFirst().sessionId())
                .as("会话键由扫描器自己算好（ADR-0029）：交给编排层从 conversationId 派生的话，"
                        + "那条路上必须有一个\"自带会话身份\"的隐式分支，而分支的判据借的是另一个"
                        + "字段的语义")
                .isNotNull()
                .contains(":cron:" + DUE_ID + ":")
                .startsWith("claw4j:user:");
        assertThat(asked.getFirst().notifyPolicy()).isEqualTo(NotifyPolicy.SILENT);
        assertThat(fired("ok")).isEqualTo(1);
    }

    @Test
    @DisplayName("没跑成记一次：原因原样进库，没到阈值不停用也不打扰人")
    void aFailureIsRecordedWithItsReason() {
        ScheduleStore store = mock(ScheduleStore.class);
        when(store.claim(anyInt(), any())).thenReturn(List.of(due(ObservabilityTest.DAILY_NINE)));
        when(store.fail(anyString(), any(Instant.class), anyString(), anyInt()))
                .thenReturn(Optional.of(new ScheduleStore.AfterFailure(1, true, null)));
        Recorder delivery = new Recorder();

        scanner(store, message -> {
            throw new IllegalStateException("模型服务 503");
        }, List.of(delivery)).scan();

        verify(store).fail(eq(DUE_ID), any(Instant.class), contains("模型服务 503"), eq(3));
        assertThat(fired("failed")).isEqualTo(1);
        assertThat(fired("disabled")).isZero();
        assertThat(delivery.sent).as("没到阈值不该通知").isEmpty();
    }

    @Test
    @DisplayName("到了阈值：停用并推一条带最后错误的通知——无人值守唯一能被听见的地方")
    void theThirdFailureDisablesTheTaskAndTellsItsOwner() {
        ScheduleStore store = mock(ScheduleStore.class);
        when(store.claim(anyInt(), any())).thenReturn(List.of(due(ObservabilityTest.DAILY_NINE)));
        when(store.fail(anyString(), any(Instant.class), anyString(), anyInt()))
                .thenReturn(Optional.of(
                        new ScheduleStore.AfterFailure(3, false, "连续 3 次没跑成")));
        Recorder delivery = new Recorder();

        scanner(store, message -> {
            throw new IllegalStateException("模型服务 503");
        }, List.of(delivery)).scan();

        assertThat(delivery.sent).hasSize(1);
        assertThat(delivery.sent.getFirst()).contains("报一次成交额").contains("模型服务 503")
                .contains("已停用").contains("连续 3 次没跑成");
        assertThat(fired("disabled")).isEqualTo(1);
        assertThat(fired("notified")).isEqualTo(1);
    }

    @Test
    @DisplayName("cron 解析不了当场停用，不走失败计数：再试三次也不会变好")
    void aBrokenCronIsDisabledWithoutCountingFailures() {
        ScheduleStore store = mock(ScheduleStore.class);
        when(store.claim(anyInt(), any())).thenReturn(List.of(due("每天九点")));
        Recorder delivery = new Recorder();
        AtomicInteger launched = new AtomicInteger();

        scanner(store, message -> {
            launched.incrementAndGet();
            return Optional.of("不该跑到这里");
        }, List.of(delivery)).scan();

        verify(store).disable(eq(DUE_ID), contains("cron 解析不了"));
        verify(store, never()).fail(anyString(), any(Instant.class), anyString(), anyInt());
        assertThat(launched.get()).as("cron 都坏了，不该去问模型").isZero();
        assertThat(delivery.sent).hasSize(1);
    }

    @Test
    @DisplayName("两种跑不起来各记一次失败：没有可用的 Agent、这一轮根本没开跑")
    void everyWayOfNotRunningIsAFailure() {
        ScheduleStore store = mock(ScheduleStore.class);
        when(store.fail(anyString(), any(Instant.class), anyString(), anyInt()))
                .thenReturn(Optional.of(new ScheduleStore.AfterFailure(1, true, null)));
        when(store.claim(anyInt(), any())).thenReturn(List.of(due(ObservabilityTest.DAILY_NINE)));

        // ① 没有可用的 Agent
        scanner(store, null, List.of()).scan();
        verify(store).fail(eq(DUE_ID), any(Instant.class), contains("没有可用的 Agent"), eq(3));

        // ② 门在，但这一轮没开跑（没有 run 存储）
        scanner(store, message -> Optional.empty(), List.of()).scan();
        verify(store).fail(eq(DUE_ID), any(Instant.class), contains("没有 run 存储"), eq(3));
    }

    @Test
    @DisplayName("任务要用的工具改成要人批：同样当场停用，而且理由点名是哪个工具——不是「跑失败了」")
    void aTaskNeedingAnApprovalDisablesImmediately() {
        ScheduleStore store = mock(ScheduleStore.class);
        when(store.claim(anyInt(), any())).thenReturn(List.of(dueNeeding(ObservabilityTest.DAILY_NINE)));
        Recorder delivery = new Recorder();

        // 到点那一刻没人能点按钮：这类工具不属于"一次授权、多次执行"
        scanner(store, message -> Optional.of("不该跑到这里"), List.of(delivery),
                new ApprovalRequiredTools(Set.of(TOOL))).scan();

        verify(store).disable(eq(DUE_ID), contains(TOOL));
        verify(store, never()).fail(anyString(), any(Instant.class), anyString(), anyInt());
        assertThat(delivery.sent).hasSize(1);
        assertThat(delivery.sent.getFirst()).contains("报一次成交额").contains(TOOL);
    }

    @Test
    @DisplayName("cron 口径：只认 6 段、九点是九点、时区认不出来就报错")
    void cronSemantics() {
        // 5 段不猜秒，当场报错并带上原文——这句话要原样交给模型
        assertThatThrownBy(() -> ScheduleStore.parse("0 9 * * *"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("要 6 段");

        var nine = ScheduleStore.nextRunAt(ObservabilityTest.DAILY_NINE, "Asia/Shanghai",
                Instant.parse("2026-11-02T00:00:00Z")).orElseThrow();
        assertThat(nine).as("上海九点 = UTC 一点").isEqualTo(Instant.parse("2026-11-02T01:00:00Z"));

        assertThatThrownBy(() -> ScheduleStore.firstRunAt("0 0 9 * * *", "Mars/Olympus"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("时区认不出来");
    }

    @Test
    @DisplayName("库读不出来时这一轮跳过：后台任务不抛栈、不记失败、下一轮再来")
    void aBrokenTableSkipsTheRoundWithoutFailingTheTasks() {
        ScheduleStore store = mock(ScheduleStore.class);
        // 迁移没跑过、连接断了：认领这一步就炸了（这一层不吞，调度器要接住）
        when(store.claim(anyInt(), any())).thenThrow(new IllegalStateException("表不存在"));
        Recorder delivery = new Recorder();

        scanner(store, message -> Optional.of("不该跑到这里"), List.of(delivery)).scan();

        verify(store, never()).settle(anyString(), any(Instant.class));
        verify(store, never()).fail(anyString(), any(Instant.class), anyString(), anyInt());
        assertThat(delivery.sent).isEmpty();
        assertThat(fired("ok") + fired("failed")).isZero();
    }

    private ScheduleScanner scanner(ScheduleStore store, TaskLauncher launcher,
                                    List<OutboundDelivery> deliveries) {
        return scanner(store, launcher, deliveries, noApprovals);
    }

    private ScheduleScanner scanner(ScheduleStore store, TaskLauncher launcher,
                                    List<OutboundDelivery> deliveries, ApprovalRequiredTools approvals) {
        return new ScheduleScanner(store, launcher, new ScheduleAuthorization(approvals),
                deliveries, ScheduleProperties.defaults(), registry);
    }

    /** 到点的那一条。身份只有 {@code owner_user_id}，审批名单由 {@link ScheduleAuthorization} 现查。 */
    private static ScheduleStore.Due due(String cron) {
        return due(cron, List.of());
    }

    /** 声明了一个工具的任务：到点之前要再核一遍"它是不是要人批"。 */
    private static ScheduleStore.Due dueNeeding(String cron) {
        return due(cron, List.of(TOOL));
    }

    private static ScheduleStore.Due due(String cron, List<String> requiredTools) {
        return new ScheduleStore.Due(DUE_ID, "u-1", "feishu", "oc_1", "报一次成交额", cron,
                "Asia/Shanghai", NotifyPolicy.SILENT, "u-1", requiredTools, Instant.now(), 0);
    }

    /** 没被记过的档位是 0，不是"没有这个计数器"。 */
    private double fired(String outcome) {
        var counter = registry.find(ScheduleScanner.METRIC).tag("outcome", outcome).counter();
        return counter == null ? 0 : counter.count();
    }

    /** 收集推出去的话：停用通知的原文就是这一组的断言对象。 */
    private static final class Recorder implements OutboundDelivery {

        private final List<String> sent = new ArrayList<>();

        @Override
        public String channel() {
            return "feishu";
        }

        @Override
        public void send(String channelRef, String text) {
            sent.add(text);
        }
    }

    private double counter(String name, String... tags) {
        var counter = registry.find(name).tags(tags).counter();
        assertThat(counter).as("%s %s 应该被记过一次以上", name, List.of(tags)).isNotNull();
        return counter.count();
    }

    private static ChatResponse withUsage(int promptTokens, int completionTokens) {
        return ChatResponse.builder()
                .generations(List.of(new Generation(new AssistantMessage("答"))))
                .metadata(ChatResponseMetadata.builder()
                        .model("deepseek-chat")
                        .usage(new DefaultUsage(promptTokens, completionTokens))
                        .build())
                .build();
    }

    private static ChatResponse withoutUsage(String text) {
        return ChatResponse.builder()
                .generations(List.of(new Generation(new AssistantMessage(text))))
                .build();
    }

    @Test
    @DisplayName("工具调用编号：从观测上下文取到，写进工具上下文再交给工具（票 06）")
    void toolCallIdReachesToolContext() {
        ObservationRegistry observations = ObservationRegistry.create();
        // Micrometer 的 registry 在**一个 handler 都没有**时整体退化成 noop：连 context 都被换成
        // NoopContext（`Observation.getContext()` 读不到我们自己那份）。挂一个什么都不做的 handler，
        // 才等价于「部署里开了观测」的那种 registry。
        observations.observationConfig().observationHandler(new ObservationHandler<Observation.Context>() {

            @Override
            public boolean supportsContext(Observation.Context context) {
                return true;
            }
        });
        List<String> seen = new CopyOnWriteArrayList<>();
        ToolDefinition definition = ToolDefinition.builder()
                .name("querySales")
                .description("看得到调用编号的工具")
                .inputSchema("{\"type\":\"object\"}")
                .build();
        ToolCallback tool = new ToolCallback() {

            @Override
            public ToolDefinition getToolDefinition() {
                return definition;
            }

            @Override
            public String call(String toolInput) {
                return "128400";
            }

            @Override
            public String call(String toolInput, ToolContext toolContext) {
                Object id = toolContext == null ? null : toolContext.getContext().get(ContextKeys.TOOL_CALL_ID);
                seen.add(id == null ? "<none>" : id.toString());
                return "128400";
            }
        };
        ToolCallback wrapped = new MeteredToolCallback(tool, null, null, observations);

        // 模拟框架：建好带 toolCallId 的观测上下文，并在它的 scope 里调工具
        // （DefaultToolCallingManager 就是这么做的，2.0.2 `:313-328`）。
        ToolCallingObservationContext callContext = ToolCallingObservationContext.builder()
                .toolDefinition(definition)
                .toolCallId("call_abc")
                .build();
        Observation observation = Observation.createNotStarted("tool.call",
                (Supplier<ToolCallingObservationContext>) () -> callContext, observations);
        observation.start();
        try (Observation.Scope ignored = observation.openScope()) {
            assertThat(observations.getCurrentObservation())
                    .as("装置自检：观测必须在 scope 里可见，否则下面测的不是实现")
                    .isNotNull();
            assertThat(observations.getCurrentObservation().getContext())
                    .as("装置自检：上下文要是 tool 那一种（没挂 handler 时 Micrometer 会给 NoopContext）")
                    .isInstanceOf(ToolCallingObservationContext.class);
            wrapped.call("{}", new ToolContext(Map.of(ContextKeys.EXECUTION_ID, "run-1")));
        }
        finally {
            observation.stop();
        }

        assertThat(seen)
                .as("工具读不到编号的话，同参数两次调用在审计里仍然分不开")
                .containsExactly("call_abc");
    }

    @Test
    @DisplayName("没有观测时不留空键，且原样透传同一个上下文（票 06）")
    void noObservationMeansNoToolCallId() {
        List<ToolContext> seen = new CopyOnWriteArrayList<>();
        ToolCallback tool = new ToolCallback() {

            private final ToolDefinition definition = ToolDefinition.builder()
                    .name("querySales")
                    .description("没有观测时的工具")
                    .inputSchema("{\"type\":\"object\"}")
                    .build();

            @Override
            public ToolDefinition getToolDefinition() {
                return definition;
            }

            @Override
            public String call(String toolInput) {
                return "128400";
            }

            @Override
            public String call(String toolInput, ToolContext toolContext) {
                seen.add(toolContext);
                return "128400";
            }
        };
        // 旧构造 = NOOP 注册表：与没有 actuator 的部署同一条路径
        ToolCallback wrapped = new MeteredToolCallback(tool, null);
        ToolContext original = new ToolContext(Map.of(ContextKeys.EXECUTION_ID, "run-1"));

        wrapped.call("{}", original);

        assertThat(seen).containsExactly(original);
        assertThat(seen.get(0))
                .as("拿不到就原样传，不新建一层、也不留一个值为 null 的键")
                .isSameAs(original);
        assertThat(seen.get(0).getContext()).doesNotContainKey(ContextKeys.TOOL_CALL_ID);
    }

    @Test
    @DisplayName("审计归属：没接上写 unknown，接上了写 agent 名（ADR-0037 票 01）")
    void auditScopeNeverLeavesAgentNull() {
        assertThat(AuditEvent.Scope.of("run-1", "session-1", null, "http").agentId())
                .as("OpenClaw 的 agentId 必填：取不到也要留一个可数的值")
                .isEqualTo("unknown");
        assertThat(AuditEvent.Scope.of("run-1", "session-1", "ops", null, "http").agentId())
                .isEqualTo("ops");
        assertThat(AuditEvent.Scope.of("run-1", "session-1", "  ", null, "http").agentId())
                .isEqualTo("unknown");
    }
}
