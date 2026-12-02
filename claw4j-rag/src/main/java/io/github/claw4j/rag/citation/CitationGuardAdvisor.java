package io.github.claw4j.rag.citation;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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

import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 出站前校验回答有没有标出处，缺了就补一份本轮资料清单（ADR-0062）。
 *
 * <p><b>为什么要有这一层</b>：提示词里写着"要标出处"，注入格式也带 {@code [n]}，但模型可以整段
 * 不照做，而系统一声不响——2026-12-02 的 E5 验收三问一个编号都没有。这类缺陷属于"看起来完整"，
 * 只能靠确定性判定抓，不能靠提示词。补的清单不声明因果（不说哪句用了哪段），只保证用户回得去原文。
 *
 * <p><b>order 为什么比检索小 1</b>（{@code RagAutoConfiguration#ORDER − 1}）：
 * <ul>
 *   <li>比检索 advisor 小 → 在它<b>外层</b>，{@code after}/流式收尾才看得到最终回答；排在里层就
 *       只能看到检索之前的东西。
 *   <li>比出站脱敏大 → 在脱敏<b>里层</b>，补上去的路径与段号照样会被打码；排在脱敏外面，
 *       就留了一条绕过脱敏的新出口。
 * </ul>
 *
 * <p>注入的段落从 {@link RetrievalAugmentationAdvisor#DOCUMENT_CONTEXT} 取：框架的 {@code after}
 * 已把检索结果放进响应的 context，流式的每个 chunk 也带着请求 context（{@code ChatModelStreamAdvisor}
 * 用 {@code request.context()} 建响应）。取不到就什么都不做——那是"这一轮没检索"，不是"检索了但没引用"。
 */
public final class CitationGuardAdvisor implements CallAdvisor, StreamAdvisor {

    private static final Logger log = LoggerFactory.getLogger(CitationGuardAdvisor.class);

    /** 指标名。标签只有一个 {@code result}，值见 {@link Citation.Verdict#tag()}。 */
    static final String METRIC = "claw4j.rag.citation";

    private final int order;

    private final MeterRegistry meters;

    /**
     * @param order  见类注释：必须是"检索 advisor 的 order − 1"
     * @param meters 指标出口，可空（没有指标采集时只记日志）
     */
    public CitationGuardAdvisor(int order, MeterRegistry meters) {
        this.order = order;
        this.meters = meters;
    }

    @Override
    public String getName() {
        return "citationGuardAdvisor";
    }

    @Override
    public int getOrder() {
        return order;
    }

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest request, CallAdvisorChain chain) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(chain, "chain");
        ChatClientResponse response = chain.nextCall(request);
        if (response == null) {
            return null;
        }
        String answer = textOf(response);
        String footer = footerFor(response, answer);
        return footer.isEmpty() ? response : withText(response, answer + footer);
    }

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest request, StreamAdvisorChain chain) {
        Objects.requireNonNull(request, "request");
        Objects.requireNonNull(chain, "chain");
        // 状态建在 defer 里：那是"这一次订阅"的状态，挂在字段上会被并发订阅互相冲掉。
        return Flux.defer(() -> {
            StringBuilder seen = new StringBuilder();
            AtomicReference<ChatClientResponse> last = new AtomicReference<>();
            return chain.nextStream(request)
                    .doOnNext(chunk -> {
                        last.set(chunk);
                        seen.append(textOf(chunk));
                    })
                    // 收尾多发一块：与出站脱敏同一手法。判定要等全文拼完才能做，所以只能放在末尾。
                    .concatWith(Flux.defer(() -> {
                        ChatClientResponse chunk = last.get();
                        if (chunk == null) {
                            return Flux.<ChatClientResponse>empty();
                        }
                        String footer = footerFor(chunk, seen.toString());
                        return footer.isEmpty()
                                ? Flux.<ChatClientResponse>empty()
                                : Flux.just(withText(chunk, footer));
                    }));
        });
    }

    /**
     * 该补的清单。返回空串表示不用动。
     *
     * <p>这里同时是指标的唯一记账点：判定只在"这一轮确实注入了段落"时发生，闲聊与零命中都不进分母。
     */
    private String footerFor(ChatClientResponse response, String answer) {
        List<Document> injected = injectedOf(response);
        if (injected.isEmpty()) {
            return "";
        }
        Citation.Verdict verdict = Citation.verdict(answer, injected.size());
        record(verdict);
        if (verdict == Citation.Verdict.OK) {
            return "";
        }
        log.warn("回答没有标注出处：引用={} 注入={} 段，已补资料清单", Citation.numbers(answer),
                injected.size());
        return Citation.sources(injected);
    }

    private void record(Citation.Verdict verdict) {
        if (meters == null) {
            return;
        }
        Counter.builder(METRIC)
                .description("回答的出处校验：合规 / 没标 / 编号越界")
                .tag("result", verdict.tag())
                .register(meters)
                .increment();
    }

    /** 框架放在响应 context 里的注入段落。类型不对就当没有：宁可漏判，也不在这里抛。 */
    private static List<Document> injectedOf(ChatClientResponse response) {
        if (response == null || response.context() == null) {
            return List.of();
        }
        Object raw = response.context().get(RetrievalAugmentationAdvisor.DOCUMENT_CONTEXT);
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        return list.stream()
                .filter(Document.class::isInstance)
                .map(Document.class::cast)
                .toList();
    }

    private static String textOf(ChatClientResponse response) {
        ChatResponse chatResponse = response == null ? null : response.chatResponse();
        if (chatResponse == null || chatResponse.getResult() == null
                || chatResponse.getResult().getOutput() == null) {
            return "";
        }
        String text = chatResponse.getResult().getOutput().getText();
        return text == null ? "" : text;
    }

    private static ChatClientResponse withText(ChatClientResponse response, String text) {
        ChatResponse.Builder builder = ChatResponse.builder();
        if (response.chatResponse() != null) {
            builder.from(response.chatResponse());
        }
        ChatResponse rebuilt = builder.generations(List.of(new Generation(new AssistantMessage(text)))).build();
        return response.mutate().chatResponse(rebuilt).build();
    }
}
