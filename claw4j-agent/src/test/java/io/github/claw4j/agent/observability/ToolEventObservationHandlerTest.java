package io.github.claw4j.agent.observability;

import io.github.claw4j.domain.ContextKeys;
import io.github.claw4j.domain.turn.TurnEvent;
import io.github.claw4j.domain.turn.TurnEventSink;
import io.github.claw4j.exec.ApprovalPendingStop;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.observation.ChatClientObservationContext;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.DefaultToolCallingChatOptions;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 工具观测翻成会话事件。
 *
 * <p>这五条对的是五种真实形状：正常跑完（页面要两张卡）、链上没会话（不发，不猜）、
 * 工具抛异常（结束那条要能被看成失败）、**父链中间隔着一串 advisor**（实测要穿 9 层才到
 * {@code spring.ai.chat.client}）、以及非流式那一轮走的模型观测层。
 *
 * <p>用真的 {@link ObservationRegistry} 与真的观测上下文：这个类的全部价值就是"框架发的东西
 * 我们收得到、且落在对的会话上"，用假对象断言不到那件事。
 */
class ToolEventObservationHandlerTest {

    private final ObservationRegistry registry = ObservationRegistry.create();

    private final RecordingSink sink = new RecordingSink();

    @Test
    void toolRunBecomesStartedAndFinishedOnTheCallersSession() {
        registry.observationConfig().observationHandler(new ToolEventObservationHandler(sink));

        Observation chat = chatClientObservation("c-42");
        Observation tool = toolObservation("read_file", chat);
        tool.start().stop();

        assertEquals(List.of(TurnEvent.TOOL_STARTED, TurnEvent.TOOL_FINISHED), sink.types(),
                "一次工具执行应当正好两条：开始与结束");
        assertEquals("read_file", sink.texts().get(0), "开始那条只带工具名");
        assertTrue(sink.texts().get(1).startsWith("read_file · "),
                "结束那条要带耗时，页面上那张卡才知道自己跑了多久：实际 " + sink.texts().get(1));
        assertEquals(List.of("c-42", "c-42"), sink.chatIds(),
                "两条都落在这一轮的会话上；落错会话比不发更糟");
    }

    @Test
    void sessionIsFoundThroughTheAdvisorChain() {
        registry.observationConfig().observationHandler(new ToolEventObservationHandler(sink));

        Observation cursor = chatClientObservation("c-advisors");
        for (int i = 0; i < 9; i++) {
            cursor = Observation.createNotStarted("spring.ai.advisor", registry)
                    .parentObservation(cursor)
                    .start();
        }
        toolObservation("refundStatusBreakdown", cursor).start().stop();

        assertEquals(List.of("c-advisors", "c-advisors"), sink.chatIds(),
                "父链上隔着一串 advisor 也要找得到；这条是 MAX_PARENT_DEPTH 的回归");
    }

    @Test
    void sameObservationStartedTwiceEmitsOnce() {
        registry.observationConfig().observationHandler(new ToolEventObservationHandler(sink));

        // 框架先 start() 再 observe(...)，而 observe 内部又 start 一次：同一条观测会走两遍回调。
        // 不去重的话，页面上每次工具都会出两张一模一样的卡片（2026-12-04 实跑见过）。
        Observation tool = toolObservation("read_file", chatClientObservation("c-double"));
        tool.start().start();
        tool.stop();
        tool.stop();

        assertEquals(List.of(TurnEvent.TOOL_STARTED, TurnEvent.TOOL_FINISHED), sink.types(),
                "同一条观测只该出一对事件");
    }

    @Test
    void waitingForApprovalIsNotAFailure() {
        registry.observationConfig().observationHandler(new ToolEventObservationHandler(sink));

        Observation tool = toolObservation("Bash", chatClientObservation("c-approve"));
        try {
            tool.observe(() -> {
                throw new ApprovalPendingStop("approval-1", "Bash");
            });
        }
        catch (ApprovalPendingStop expected) {
            // 同上：异常照旧往上抛。
        }

        assertEquals(List.of(TurnEvent.TOOL_STARTED, TurnEvent.APPROVAL_PENDING), sink.types(),
                "等批要报成 approval.pending，不能报成失败——红卡片不会让人想到「去批一下」");
        assertEquals("Bash · 等你批", sink.texts().get(1));
    }

    @Test
    void noSessionOnTheChainMeansNoEvent() {
        registry.observationConfig().observationHandler(new ToolEventObservationHandler(sink));

        // 父观测没有 Prompt（不在某一轮里，例如子 Agent 或直接调用）：不发，也不猜一个会话出来。
        Observation bare = Observation.createNotStarted("spring.ai.chat.client", registry).start();
        toolObservation("read_file", bare).start().stop();

        assertEquals(List.of(), sink.types(), "找不到会话就什么都不发");
    }

    @Test
    void throwingToolIsMarkedFailed() {
        registry.observationConfig().observationHandler(new ToolEventObservationHandler(sink));

        Observation chat = chatClientObservation("c-7");
        Observation tool = toolObservation("exec", chat);
        try {
            tool.observe(() -> {
                throw new IllegalStateException("boom");
            });
        }
        catch (IllegalStateException expected) {
            // 观测不吞异常：异常照旧往上抛，我们只负责在结束那条上留下"失败"。
        }

        assertEquals(List.of(TurnEvent.TOOL_STARTED, TurnEvent.TOOL_FINISHED), sink.types(),
                "失败也要有结束那条，否则卡片永远转圈");
        assertTrue(sink.texts().get(1).endsWith(" · 失败"),
                "失败要看得出是失败：实际 " + sink.texts().get(1));
    }

    /** 默认档不许把参数带出来：这条是 ADR-0073 的规矩，改档时最容易顺手改掉。 */
    @Test
    void explainKeepsTheCurrentWording() {
        registry.observationConfig().observationHandler(new ToolEventObservationHandler(sink));

        toolObservation("read_file", chatClientObservation("c-explain"),
                "{\"pattern\":\"customer-recon-*.csv\"}", "{\"rows\":3}").start().stop();

        assertEquals("read_file", sink.texts().get(0), "默认档开始那条只有工具名");
        assertTrue(sink.texts().get(1).startsWith("read_file · "), "结束那条仍是 名字 · 耗时");
        assertTrue(!sink.texts().get(1).contains("customer-recon"),
                "默认档不许把参数带到事件流里：实际 " + sink.texts().get(1));
    }

    @Test
    void rawCarriesArgumentsOnStart() {
        registry.observationConfig().observationHandler(
                new ToolEventObservationHandler(sink, true));

        toolObservation("read_file", chatClientObservation("c-raw-start"),
                "{\"pattern\":\"customer-recon-*.csv\"}", "{\"rows\":3}").start().stop();

        assertEquals("read_file · {\"pattern\":\"customer-recon-*.csv\"}", sink.texts().get(0),
                "raw 档要能看出它去找什么——三行 Glob 看不出分别，就看不出它找错了地方");
    }

    @Test
    void rawCarriesResultOnFinish() {
        registry.observationConfig().observationHandler(
                new ToolEventObservationHandler(sink, true));

        toolObservation("read_file", chatClientObservation("c-raw-finish"),
                "{}", "{\"rows\":3}").start().stop();

        assertTrue(sink.texts().get(1).endsWith(" · {\"rows\":3}"),
                "raw 档结束那条带结果摘要：实际 " + sink.texts().get(1));
    }

    @Test
    void rawTruncatesLongPayloads() {
        registry.observationConfig().observationHandler(
                new ToolEventObservationHandler(sink, true));

        toolObservation("read_file", chatClientObservation("c-raw-long"),
                "x".repeat(500), "y".repeat(900)).start().stop();

        String started = sink.texts().get(0);
        assertTrue(started.endsWith("…"), "超长参数要截断并标出来：实际结尾 " + started.substring(started.length() - 3));
        assertTrue(started.length() <= "read_file · ".length() + 201,
                "截断到 200 字符 + 省略号：实际 " + started.length());
        assertTrue(sink.texts().get(1).contains("…"), "超长结果同样截断");
    }

    /** 模型观测那一层也认：非流式那一轮走的是它（流式那一轮是 chat.client 那层）。 */
    @Test
    void sessionIsAlsoFoundOnTheChatModelLevel() {
        registry.observationConfig().observationHandler(new ToolEventObservationHandler(sink));

        Prompt prompt = new Prompt("查一下",
                DefaultToolCallingChatOptions.builder().toolContext(ContextKeys.CHAT_REF, "c-model").build());
        ChatModelObservationContext context = ChatModelObservationContext.builder()
                .prompt(prompt)
                .provider("stub")
                .build();
        Observation chat = Observation.createNotStarted("gen_ai.chat", () -> context, registry).start();
        toolObservation("read_file", chat).start().stop();

        assertEquals(List.of("c-model", "c-model"), sink.chatIds(), "模型观测那一层同样带会话键");
    }

    /** 这一轮的样子：{@code spring.ai.chat.client} 那条观测，请求里带着有 {@code ToolContext} 的 Prompt。 */
    private Observation chatClientObservation(String chatId) {
        Prompt prompt = new Prompt("查一下 11 月的退款",
                DefaultToolCallingChatOptions.builder().toolContext(ContextKeys.CHAT_REF, chatId).build());
        ChatClientObservationContext context = ChatClientObservationContext.builder()
                .request(ChatClientRequest.builder().prompt(prompt).build())
                .build();
        return Observation.createNotStarted("spring.ai.chat.client", () -> context, registry).start();
    }

    private Observation toolObservation(String name, Observation parent) {
        return toolObservation(name, parent, "{}", null);
    }

    private Observation toolObservation(String name, Observation parent, String arguments, String result) {
        ToolCallingObservationContext context = ToolCallingObservationContext.builder()
                .toolDefinition(ToolDefinition.builder().name(name).description("测试用").inputSchema("{}").build())
                .toolType("function")
                .toolCallId("call-" + name)
                .toolCallArguments(arguments)
                .toolCallResult(result)
                .build();
        return Observation.createNotStarted("spring.ai.tool", () -> context, registry).parentObservation(parent);
    }

    /** 记下发了什么，顺序照原样——顺序在这里是契约的一部分（先开始后结束）。 */
    private static final class RecordingSink implements TurnEventSink {

        private final List<String> types = new ArrayList<>();

        private final List<String> texts = new ArrayList<>();

        private final List<String> chatIds = new ArrayList<>();

        @Override
        public void emit(String chatId, String type, String text, String executionId) {
            chatIds.add(chatId);
            types.add(type);
            texts.add(text);
        }

        List<String> types() {
            return types;
        }

        List<String> texts() {
            return texts;
        }

        List<String> chatIds() {
            return chatIds;
        }
    }
}
