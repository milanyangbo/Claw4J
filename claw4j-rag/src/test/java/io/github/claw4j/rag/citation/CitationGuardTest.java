package io.github.claw4j.rag.citation;

import io.github.claw4j.rag.index.KnowledgeIndexer;
import io.github.claw4j.rag.store.RagMetadata;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisor;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.document.Document;
import org.springframework.ai.rag.advisor.RetrievalAugmentationAdvisor;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 出站前的出处校验（ADR-0062）。
 *
 * <p>验的是"模型的回答出站之后，用户能不能回到原文"，不是"提示词里有没有写要标出处"。
 * 后者已经写了，而 E5 验收三问一个编号都没有——所以这一层不能靠提示词。
 */
class CitationGuardTest {

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    @Test
    @DisplayName("编号都在范围内：原样返回，一个字都不加")
    void keepsCompliantAnswer() {
        String answer = "差旅上限 300 元（见 [1]），超出的要先审批（见 [2]）。";

        ChatClientResponse guarded = guard().adviseCall(request(),
                callChain(answer, docs(2)));

        assertThat(textOf(guarded))
                .as("合规的回答不该被改动：补清单会让每条回答都多一截废话")
                .isEqualTo(answer);
        assertThat(meters.get("claw4j.rag.citation").tag("result", "ok").counter().count())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("一个编号都没有：补一份本轮资料，用户至少回得去原文")
    void appendsSourcesWhenModelForgot() {
        String answer = "依据不足，建议向财务或 HR 核实。";

        String guarded = textOf(guard().adviseCall(request(), callChain(answer, docs(3))));

        assertThat(guarded)
                .startsWith(answer)
                .contains("资料：")
                .contains("[1] returns/a1.md 第 1 段")
                .contains("[3] returns/a3.md 第 1 段");
        assertThat(meters.get("claw4j.rag.citation").tag("result", "missing").counter().count())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("编号越界：比不标更坏——它指向一段不存在的原文")
    void outOfRangeCountsAsMissing() {
        String answer = "上限是 500 元（见 [7]）。";

        String guarded = textOf(guard().adviseCall(request(), callChain(answer, docs(2))));

        assertThat(guarded)
                .as("只注入 2 段却引了 [7]，越界同样要补清单")
                .contains("资料：")
                .contains("[2] returns/a2.md 第 1 段");
        assertThat(meters.get("claw4j.rag.citation").tag("result", "out_of_range").counter().count())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("这一轮没检索到段落：不判、不补——零命中要的是「说无法核实」")
    void noDocumentsNothingToCheck() {
        String answer = "这一轮没有查到相关资料，无法核实。";

        ChatClientResponse guarded = guard().adviseCall(request(), callChain(answer, List.of()));

        assertThat(textOf(guarded)).isEqualTo(answer);
        assertThat(meters.find("claw4j.rag.citation").counter())
                .as("没有可引的东西就不该记判定：否则合规率的分母里混进闲聊")
                .isNull();
    }

    @Test
    @DisplayName("段落很多时清单要截断：全列出来会把回答淹掉")
    void capsLongSourceList() {
        String guarded = textOf(guard().adviseCall(request(),
                callChain("没有出处。", docs(8))));

        assertThat(guarded)
                .contains("[5] returns/a5.md 第 1 段")
                .doesNotContain("[6]")
                .contains("等 8 段");
    }

    @Test
    @DisplayName("流式：原样透传每一块，收尾多发一块清单")
    void streamGetsFooterAsExtraChunk() {
        List<ChatClientResponse> chunks = guard()
                .adviseStream(request(), streamChain(List.of("依据不足，", "建议核实。"), docs(2)))
                .collectList()
                .block();

        assertThat(chunks).hasSize(3);
        assertThat(chunks.subList(0, 2))
                .extracting(CitationGuardTest::textOf)
                .containsExactly("依据不足，", "建议核实。");
        assertThat(textOf(chunks.get(2)))
                .as("两条出口行为必须一致：同步补了、流式不补，是最难发现的那种不一致")
                .contains("资料：");
    }

    @Test
    @DisplayName("流式合规：不多发那一块")
    void streamStaysQuietWhenCompliant() {
        List<ChatClientResponse> chunks = guard()
                .adviseStream(request(), streamChain(List.of("见 [1]。", "以上。"), docs(1)))
                .collectList()
                .block();

        assertThat(chunks).hasSize(2);
        assertThat(meters.get("claw4j.rag.citation").tag("result", "ok").counter().count())
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("三个标签各记各的：合规率要能算，也要能分清「没标」与「乱标」")
    void recordsVerdictMetric() {
        CitationGuardAdvisor guard = guard();

        guard.adviseCall(request(), callChain("见 [1]。", docs(1)));
        guard.adviseCall(request(), callChain("没有编号。", docs(1)));
        guard.adviseCall(request(), callChain("见 [9]。", docs(1)));

        assertThat(meters.get("claw4j.rag.citation").tag("result", "ok").counter().count())
                .as("三种情形各一条，混在一起就只能看到总数，分不出是提示词没被遵守还是模型在瞎编号")
                .isEqualTo(1.0);
        assertThat(meters.get("claw4j.rag.citation").tag("result", "missing").counter().count())
                .isEqualTo(1.0);
        assertThat(meters.get("claw4j.rag.citation").tag("result", "out_of_range").counter().count())
                .isEqualTo(1.0);
    }

    // ---- 夹具 ----

    private CitationGuardAdvisor guard() {
        return new CitationGuardAdvisor(0, meters);
    }

    private static ChatClientRequest request() {
        return ChatClientRequest.builder()
                .prompt(new org.springframework.ai.chat.prompt.Prompt("问点什么"))
                .build();
    }

    /** 注入的段落：与 {@code formatDocuments} 同序，编号从 1 起。 */
    private static List<Document> docs(int count) {
        List<Document> documents = new ArrayList<>(count);
        for (int i = 1; i <= count; i++) {
            documents.add(new Document("d" + i, "内容 " + i,
                    RagMetadata.of("returns/a" + i + ".md", KnowledgeIndexer.SOURCE_KIND, "1", "hash", null)));
        }
        return List.copyOf(documents);
    }

    private static CallAdvisorChain callChain(String answer, List<Document> injected) {
        ChatClientResponse response = response(answer, injected);
        return new CallAdvisorChain() {
            @Override
            public ChatClientResponse nextCall(ChatClientRequest request) {
                return response;
            }

            @Override
            public List<CallAdvisor> getCallAdvisors() {
                return List.of();
            }

            @Override
            public CallAdvisorChain copy(CallAdvisor advisor) {
                return this;
            }
        };
    }

    /**
     * 流式的块也带着请求 context——框架的 {@code ChatModelStreamAdvisor} 用
     * {@code request.context()} 建每个 chunk 的响应，所以检索结果在每一块上都能读到。
     */
    private static StreamAdvisorChain streamChain(List<String> deltas, List<Document> injected) {
        return new StreamAdvisorChain() {
            @Override
            public Flux<ChatClientResponse> nextStream(ChatClientRequest request) {
                return Flux.fromIterable(deltas).map(delta -> response(delta, injected));
            }

            @Override
            public List<StreamAdvisor> getStreamAdvisors() {
                return List.of();
            }

            @Override
            public StreamAdvisorChain copy(StreamAdvisor advisor) {
                return this;
            }
        };
    }

    private static ChatClientResponse response(String text, List<Document> injected) {
        ChatResponse chatResponse = ChatResponse.builder()
                .generations(List.of(new Generation(new AssistantMessage(text))))
                .build();
        ChatClientResponse.Builder builder = ChatClientResponse.builder().chatResponse(chatResponse);
        if (!injected.isEmpty()) {
            builder.context(Map.of(RetrievalAugmentationAdvisor.DOCUMENT_CONTEXT, injected));
        }
        return builder.build();
    }

    private static String textOf(ChatClientResponse response) {
        return response.chatResponse().getResult().getOutput().getText();
    }
}
