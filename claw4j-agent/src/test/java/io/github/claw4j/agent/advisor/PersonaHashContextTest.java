package io.github.claw4j.agent.advisor;

import io.github.claw4j.domain.ContextKeys;
import io.github.claw4j.persona.GlossarySection;
import io.github.claw4j.persona.Persona;
import io.github.claw4j.persona.PromptComposition;
import io.github.claw4j.persona.PromptSection;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.CallAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.prompt.Prompt;

import java.time.Clock;
import java.time.ZoneId;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 每轮把指纹放进请求上下文，供观测那一层落成 span 属性。
 *
 * <p>为什么值得单独钉：这一格是一条"链路两端对齐"的信息——启动日志说这一版是谁，trace 说当时跑的
 * 是哪一版。放不进去的失败姿势是安静的（span 上少一格，没人会报错），而它恰恰是出问题时要用的那一格。
 *
 * <p>这里判两件事：上下文里那一格等于算出来的那一个；以及拼装本身没被指纹改动（还是两条 system
 * 消息，稳定段在前）。
 */
class PersonaHashContextTest {

    private static final Clock CLOCK = Clock.system(ZoneId.of("Asia/Shanghai"));

    private static Persona persona() {
        return new Persona("sales", "销售助手", "你是销售助手。",
                List.of("shared/working-style.md"), Optional.empty(), List.of());
    }

    @Test
    @DisplayName("拼完之后请求上下文里有指纹，值与独立算出来的一致")
    void putsFingerprintIntoRequestContext() {
        List<PromptSection> sections = List.of(new PromptSection("shared/working-style.md", "## 怎么接活\n\n先问清楚。"));
        List<GlossarySection> glossary = List.of(new GlossarySection("glossary/sales.md", "成交额 = sum(amount)"));
        AgentContextAdvisor advisor = new AgentContextAdvisor(persona(), sections, glossary, CLOCK);
        AtomicReference<ChatClientRequest> seen = new AtomicReference<>();

        advisor.adviseCall(ChatClientRequest.builder().prompt(new Prompt("上周成交额")).build(), chain(seen));

        assertThat(seen.get().context())
                .as("缺这一格的表现是 trace 上少一个属性，不报错")
                .containsEntry(ContextKeys.PERSONA_HASH, advisor.fingerprint());
        assertThat(advisor.fingerprint())
                .as("两处各算一遍就会漂：一处是展示，一处是判据")
                .isEqualTo(PromptComposition.fingerprint(persona(), sections, glossary));
    }

    @Test
    @DisplayName("指纹改了内容才变：同一份人设两轮走完，上下文里那格不变")
    void fingerprintDoesNotDriftBetweenTurns() {
        AgentContextAdvisor advisor = new AgentContextAdvisor(persona(), List.of(), List.of(), CLOCK);
        AtomicReference<ChatClientRequest> first = new AtomicReference<>();
        AtomicReference<ChatClientRequest> second = new AtomicReference<>();

        advisor.adviseCall(ChatClientRequest.builder().prompt(new Prompt("第一句")).build(), chain(first));
        advisor.adviseCall(ChatClientRequest.builder().prompt(new Prompt("第二句")).build(), chain(second));

        assertThat(first.get().context().get(ContextKeys.PERSONA_HASH))
                .as("同一版人设，两轮之间不该换指纹——换了就说明它把时间或历史算进去了")
                .isEqualTo(second.get().context().get(ContextKeys.PERSONA_HASH));
    }

    @Test
    @DisplayName("指纹不影响拼装：还是两条 system 消息，稳定段在前")
    void compositionIsUnchanged() {
        AgentContextAdvisor advisor = new AgentContextAdvisor(persona(), List.of(), List.of(), CLOCK);
        AtomicReference<ChatClientRequest> seen = new AtomicReference<>();

        advisor.adviseCall(ChatClientRequest.builder().prompt(new Prompt("上周成交额")).build(), chain(seen));

        List<org.springframework.ai.chat.messages.Message> messages = seen.get().prompt().getInstructions();
        assertThat(messages).as("两条 system 加原来那条用户消息，一条不能丢").hasSize(3);
        assertThat(messages.get(0)).isInstanceOf(SystemMessage.class);
        assertThat(((SystemMessage) messages.get(0)).getText()).contains("你是销售助手。");
        assertThat(messages.get(1)).isInstanceOf(SystemMessage.class);
        assertThat(((SystemMessage) messages.get(1)).getText()).contains("现在的时间");
        assertThat(messages.get(2).getText()).isEqualTo("上周成交额");
    }

    private static CallAdvisorChain chain(AtomicReference<ChatClientRequest> seen) {
        return new CallAdvisorChain() {
            @Override
            public ChatClientResponse nextCall(ChatClientRequest request) {
                seen.set(request);
                return ChatClientResponse.builder().build();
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
}
