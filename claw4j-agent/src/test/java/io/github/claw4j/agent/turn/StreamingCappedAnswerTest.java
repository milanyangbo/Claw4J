package io.github.claw4j.agent.turn;

import io.github.claw4j.agent.FixedChatModel;
import io.github.claw4j.domain.port.InboundMessage;
import io.github.claw4j.domain.port.OutboundMessage;
import io.github.claw4j.domain.principal.Principal;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.model.tool.ToolCallDecisions;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 流式入口上的「撞上限」收尾。
 *
 * <p>单独一个文件：`ChatPipelineTest` 已经顶到单文件方法数上限（26），而这条路径的失败方式
 * 恰恰是"非流式用例全绿、用户拿到的仍是框架英文原文"——2026-12-04 演示实跑 recon15 就是这样。
 * 把流式单独摆开，下次改这一段时不会因为"那个文件满了"又被跳过。
 */
class StreamingCappedAnswerTest {

    /**
     * 框架把超限变成一代回答时用的是英文原话（{@code ToolCallLimitBehavior.THROW}）。
     * 非流式入口有 {@code cappedText} 兜住，流式入口此前没有——这一条钉流式那边。
     */
    @Test
    @DisplayName("流式里撞上限那句被换成我们的话，不外泄框架原文")
    void cappedSentenceIsReplacedInTheStream() {
        List<OutboundMessage> chunks = new ArrayList<>();
        port(new FixedChatModel("Tool call limit (8) exceeded for tool 'Read'."
                + " No further calls to this tool are allowed in this turn."))
                .stream(message("chat-cap-stream", "一直查"), chunks::add);

        String text = String.join("", chunks.stream().map(OutboundMessage::text).toList());

        assertThat(text)
                .as("给用户的是我们自己的话，不是框架的 limit exceeded")
                .doesNotContain("Tool call limit")
                .contains(ChatClientAgentPort.TOOL_CALL_CAPPED);
    }

    /** 判定写宽了会误伤正常回答：带"工具调用"字样的正文不该被换掉。 */
    @Test
    @DisplayName("正常流式回答不受影响（回归）")
    void ordinaryStreamIsUntouched() {
        List<OutboundMessage> chunks = new ArrayList<>();
        port(new FixedChatModel("这一轮查了 3 次，对账差 3 单 / 1935 元。"))
                .stream(message("chat-normal-stream", "核一下"), chunks::add);

        assertThat(chunks).extracting(OutboundMessage::text)
                .containsExactly("这一轮查了 3 次，对账差 3 单 / 1935 元。", "");
        assertThat(chunks.getLast().finalChunk()).isTrue();
    }

    /**
     * 2.1 的暂停分支不改正文：模型只发了工具调用，正文是空的，编号只在元数据里。
     *
     * <p>这一帧如果按"空正文早退"跳过，用户看到的就是一片空白，编号从来没露过面——
     * 与"超限那句原样外泄"是同一类失败：非流式对、流式不对。
     */
    @Test
    @DisplayName("流式里停下等审批：把正文换成审批文案，编号与「不要再发」都在")
    void pausedStreamCarriesTheApprovalSentence() {
        ChatResponse paused = ChatResponse.builder()
                .generations(List.of(new Generation(new AssistantMessage(""))))
                .metadata(ToolCallDecisions.AWAITING_DECISION_METADATA_KEY, List.of("approval:ap-9"))
                .build();
        List<OutboundMessage> chunks = new ArrayList<>();

        port(new FixedChatModel(prompt -> paused, prompt -> Flux.just(paused)))
                .stream(message("chat-pause-stream", "跑一下"), chunks::add);

        String text = String.join("", chunks.stream().map(OutboundMessage::text).toList());

        assertThat(text)
                .as("暂停那一帧没有正文，编号只在元数据里；不换的话用户拿到的是空白")
                .contains("已提交审批")
                .contains("ap-9")
                .contains("不要再发这条命令");
    }

    private static ChatClientAgentPort port(FixedChatModel model) {
        return new ChatClientAgentPort(ChatClient.builder(model).build());
    }

    private static InboundMessage message(String chatId, String text) {
        return new InboundMessage(new Principal("u-1"), chatId, text);
    }
}
