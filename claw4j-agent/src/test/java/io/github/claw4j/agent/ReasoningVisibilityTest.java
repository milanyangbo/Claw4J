package io.github.claw4j.agent;

import io.github.claw4j.agent.turn.ChatClientAgentPort;
import io.github.claw4j.agent.turn.TurnVisibilityProperties;
import io.github.claw4j.domain.port.InboundMessage;
import io.github.claw4j.domain.principal.Principal;
import io.github.claw4j.domain.turn.TurnEvent;
import io.github.claw4j.domain.turn.TurnEventSink;
import io.github.claw4j.toolaccess.ToolCallBudget;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 推理要不要进会话事件流。
 *
 * <p>这一条验的是"页面上看不看得到它在想"。{@code thinking.delta} 只从流式帧上取得到，而那条帧
 * 只有 {@link ChatClientAgentPort} 拿得到——所以用例从 {@code stream} 进去，拿真正发出去的事件
 * 来断言，不能只测开关本身。
 *
 * <p>注意一个容易搞错的边界：正文的 {@code text.delta} 不是这里发的，是通道把
 * {@code OutboundMessage} 翻成事件时发的（{@code ChatTurnController#publish}）。所以这一层的
 * 断言里不会出现 {@code text.delta}，正文要从 {@code onChunk} 收。
 */
class ReasoningVisibilityTest {

    private final RecordingSink sink = new RecordingSink();

    @Test
    @DisplayName("默认配置下推理就发：页面第一次打开就能看到它在想")
    void reasoningIsOnByDefault() {
        ChatClientAgentPort port = port(reasoningThenAnswer("先比单号，再核对金额", "核对完了"), sink,
                TurnVisibilityProperties.defaults());

        port.stream(message("chat-think"), chunk -> { });

        assertThat(sink.types())
                .as("不配任何键时推理事件就要出现——默认关掉等于这个能力不存在")
                .contains(TurnEvent.THINKING_DELTA);
        assertThat(sink.textOf(TurnEvent.THINKING_DELTA))
                .as("推理的正文就是那一帧的原文，不改写不截断")
                .isEqualTo("先比单号，再核对金额");
    }

    @Test
    @DisplayName("推理先于第一个正文块：页面按到达顺序排，才与真实链路一致")
    void thinkingArrivesBeforeTheAnswer() {
        List<String> order = new ArrayList<>();
        RecordingSink ordered = new RecordingSink(order);
        ChatClientAgentPort port = port(reasoningThenAnswer("先看两份明细", "差额 400"), ordered,
                TurnVisibilityProperties.defaults());

        port.stream(message("chat-order"), chunk -> {
            if (!chunk.finalChunk() && !chunk.text().isEmpty()) {
                order.add("text");
            }
        });

        int thinking = order.indexOf(TurnEvent.THINKING_DELTA);
        int text = order.indexOf("text");
        assertThat(thinking).as("要有推理").isGreaterThanOrEqualTo(0);
        assertThat(text).as("要有正文").isGreaterThanOrEqualTo(0);
        assertThat(thinking).as("推理在正文之前：它本来就是正文之前的思考").isLessThan(text);
    }

    @Test
    @DisplayName("关掉之后一条推理事件都不发，正文照常")
    void offSendsNoThinkingEvents() {
        ChatClientAgentPort port = port(reasoningThenAnswer("先比单号", "核对完了"), sink,
                new TurnVisibilityProperties(TurnVisibilityProperties.REASONING_OFF,
                        TurnVisibilityProperties.TOOL_PROGRESS_EXPLAIN));

        List<String> chunks = new ArrayList<>();
        port.stream(message("chat-off"), chunk -> chunks.add(chunk.text()));

        assertThat(sink.types()).doesNotContain(TurnEvent.THINKING_DELTA);
        assertThat(String.join("", chunks)).as("关的是推理，不是整条流").contains("核对完了");
    }

    @Test
    @DisplayName("没有事件沉口时照常回答：只起 Agent 的部署不受影响")
    void noSinkMeansNoEventsButTheAnswerStillFlows() {
        ChatClientAgentPort port = ChatClientAgentPort.builder(client(reasoningThenAnswer("想想", "好了")))
                .visibility(TurnVisibilityProperties.defaults())
                .build();

        List<String> chunks = new ArrayList<>();
        port.stream(message("chat-nosink"), chunk -> chunks.add(chunk.text()));

        assertThat(String.join("", chunks)).as("正文一个字都不少").contains("好了");
    }

    @Test
    @DisplayName("不配任何键时：推理开、工具只报名字")
    void defaultsTurnReasoningOn() {
        new ApplicationContextRunner()
                .withUserConfiguration(BindingOnly.class)
                .run(context -> {
                    TurnVisibilityProperties properties = context.getBean(TurnVisibilityProperties.class);
                    assertThat(properties.reasoningVisible())
                            .as("演示页面是给人看这一轮怎么走的，默认就该看得见推理")
                            .isTrue();
                    assertThat(properties.toolProgressDetailed())
                            .as("工具详情默认保守：参数不进事件流是 ADR-0073 的规矩")
                            .isFalse();
                });
    }

    @Test
    @DisplayName("配 on 在启动期就失败：不许静默当成 stream")
    void onIsRejectedAtBindingTime() {
        new ApplicationContextRunner()
                .withUserConfiguration(BindingOnly.class)
                .withPropertyValues("claw4j.agent.reasoning=on")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(rootMessage(context.getStartupFailure()))
                            .as("报错要点得出是哪个键、以及为什么没有那个值")
                            .contains("claw4j.agent.reasoning=on")
                            .contains("只有 off 与 stream");
                });
    }

    @Test
    @DisplayName("工具详情拼错同样在启动期失败，不回落 explain")
    void unknownToolProgressFailsFast() {
        new ApplicationContextRunner()
                .withUserConfiguration(BindingOnly.class)
                .withPropertyValues("claw4j.agent.tool-progress=full")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(rootMessage(context.getStartupFailure()))
                            .contains("claw4j.agent.tool-progress=full");
                });
    }

    /**
     * 先一帧纯推理、再一帧正文的模型桩。
     *
     * <p>推理帧的正文是空串——这正是真实形状：DeepSeek 的推理帧不带 content。
     *
     * @param reasoning 推理原文
     * @param answer 正文
     * @return 模型桩
     */
    private static FixedChatModel reasoningThenAnswer(String reasoning, String answer) {
        return new FixedChatModel(prompt -> frame(null, answer),
                prompt -> Flux.just(frame(reasoning, ""), frame(null, answer)));
    }

    /**
     * 最里层的报错文本。
     *
     * <p>绑定失败会套好几层（BeanCreationException → ConfigurationPropertiesBindException →
     * 我们的解析异常），外层那句是"Error creating bean with name ..."，看的人要的是最里面那句。
     *
     * @param error 启动失败
     * @return 根因的文本
     */
    private static String rootMessage(Throwable error) {
        Throwable cursor = error;
        while (cursor.getCause() != null && cursor.getCause() != cursor) {
            cursor = cursor.getCause();
        }
        return String.valueOf(cursor.getMessage());
    }

    private static ChatResponse frame(String reasoning, String text) {
        AssistantMessage.Builder<?> builder = AssistantMessage.builder().content(text);
        if (reasoning != null) {
            builder.reasoning(ReasoningPart.of(reasoning));
        }
        return ChatResponse.builder()
                .generations(List.of(new Generation(builder.build())))
                .build();
    }

    private ChatClientAgentPort port(FixedChatModel model, TurnEventSink events,
                                     TurnVisibilityProperties visibility) {
        return ChatClientAgentPort.builder(client(model))
                .turnEvents(events)
                .visibility(visibility)
                .build();
    }

    private static ChatClient client(FixedChatModel model) {
        return ChatClient.builder(model, ObservationRegistry.NOOP, null, null,
                        ToolCallingAdvisor.builder()
                                .toolCallingManager(ToolCallBudget.toolCallingManager(
                                        ObservationRegistry.NOOP, ToolCallBudget.MAX_TOTAL_CALLS)))
                .defaultToolCallbacks(List.of())
                .build();
    }

    private static InboundMessage message(String chatId) {
        return new InboundMessage(new Principal("u-1"), chatId, "核一下 11 月的对账");
    }

    /**
     * 记下发了什么，顺序照原样——顺序在这里是契约（先推理后正文）。
     *
     * <p>可选的共享顺序表：想在一条时间线上同时看"事件"与"正文块"谁先到，就得让两边往同一个
     * 表里写；分开两个表比不出先后。
     */
    private static final class RecordingSink implements TurnEventSink {

        private final List<String> types = new ArrayList<>();

        private final List<String> texts = new ArrayList<>();

        private final List<String> order;

        RecordingSink() {
            this(new ArrayList<>());
        }

        RecordingSink(List<String> order) {
            this.order = order;
        }

        @Override
        public void emit(String chatId, String type, String text, String executionId) {
            types.add(type);
            texts.add(text);
            order.add(type);
        }

        List<String> types() {
            return types;
        }

        String textOf(String type) {
            return texts.get(types.indexOf(type));
        }
    }

    /** 只做属性绑定，不起别的 bean：这几条验的是"配错在启动期炸"，不是上下文装配。 */
    @Configuration
    @EnableConfigurationProperties(TurnVisibilityProperties.class)
    static class BindingOnly {
    }
}
