package io.github.claw4j.agent.turn;

import io.github.claw4j.domain.port.TokenBudget;
import io.github.claw4j.domain.principal.Principal;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.metadata.EmptyUsage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 额度在轮边界上的两个动作（ADR-0059）。
 *
 * <p>为什么从 {@link TokenQuota} 这一层测而不是从 {@code ChatClientAgentPort} 进：门那一侧的
 * 装配要 ChatClient、记忆、审计一整套，从那里验"撞线回哪句话"会把十件无关的事一起拖进来。
 * 这里守的规则都在这一个类里：问一次、记一笔、拿不到数时怎么算。
 */
class TokenQuotaTest {

    private FakeBudget budget;

    private SimpleMeterRegistry registry;

    private TokenQuota quota;

    @BeforeEach
    void setUp() {
        budget = new FakeBudget();
        registry = new SimpleMeterRegistry();
        quota = new TokenQuota(budget, registry);
    }

    private static Principal zhang() {
        return new Principal("zhang");
    }

    @Test
    @DisplayName("撞线回一句话，并且不记账：这一轮根本没调模型")
    void overQuotaAnswersWithoutCallingTheModel() {
        budget.exhausted = true;

        assertThat(quota.refuse(zhang()))
                .as("额度用完了得有话说，而不是让模型自己编")
                .contains(TokenQuota.OVER_QUOTA_REPLY);
        assertThat(registry.get(TurnSlots.REJECTED).tag("reason", "quota").counter().count())
                .as("拒绝要能聚合出来：只有日志的话，复盘得靠 grep")
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("还有额度时不说话，一次存储都不查")
    void underQuotaStaysQuiet() {
        assertThat(quota.refuse(zhang())).isEmpty();
        assertThat(budget.asked).isEqualTo(1);
    }

    @Test
    @DisplayName("额度没开时连问都不问：没配上限的部署不该为此每轮多一次查询")
    void disabledBudgetIsNeverAsked() {
        budget.enabled = false;

        assertThat(quota.refuse(zhang())).isEmpty();
        quota.charge(zhang(), response(100, 50));

        assertThat(budget.asked).as("enabled() 为 false 时连 allows 都不该调").isZero();
        assertThat(budget.charged).isEmpty();
    }

    @Test
    @DisplayName("记账扣的是响应里报的总量：prompt 与 completion 都要算")
    void chargeRecordsWhatTheResponseReported() {
        quota.charge(zhang(), response(1200, 340));

        assertThat(budget.charged)
                .as("只扣 prompt 的话，工具循环那几轮的输出全漏掉——那才是贵的那部分")
                .containsExactly(1540L);
    }

    @Test
    @DisplayName("拿不到 usage 时不扣，但单独计数：那是「没有数」，不是「没花钱」")
    void missingUsageIsCountedAsUnmeasured() {
        quota.charge(zhang(), response(null, null));

        assertThat(budget.charged).as("记 0 会让额度永远不涨").isEmpty();
        assertThat(registry.get(TokenQuota.UNMEASURED).counter().count())
                .as("静默地不记，等于「额度为什么不涨」没有答案")
                .isEqualTo(1.0);
    }

    @Test
    @DisplayName("响应里根本没有元数据时按「没有数」处理，不抛")
    void emptyResponseIsTreatedAsUnmeasured() {
        quota.charge(zhang(), null);
        quota.charge(zhang(), new ChatResponse(List.of()));

        assertThat(budget.charged).isEmpty();
    }

    @Test
    @DisplayName("写库失败不影响这一轮：账少一笔比回答丢了轻")
    void chargeFailureDoesNotFailTheTurn() {
        budget.failure = new IllegalStateException("库挂了");

        quota.charge(zhang(), response(10, 10));

        assertThat(registry.get(TokenQuota.ERRORS).counter().count())
                .as("少记的那一笔要留痕，否则额度悄悄变松")
                .isEqualTo(1.0);
    }

    /** 一条带 usage 的响应；两个数传 null 表示供应商没给。 */
    private static ChatResponse response(Integer promptTokens, Integer completionTokens) {
        ChatResponseMetadata metadata = ChatResponseMetadata.builder()
                .usage(promptTokens == null && completionTokens == null
                        ? new EmptyUsage() : new DefaultUsage(promptTokens, completionTokens))
                .build();
        return new ChatResponse(List.of(new Generation(new AssistantMessage("ok"))), metadata);
    }

    /** 记账用的账本：不碰库，只记下被问了什么、扣了多少。 */
    private static final class FakeBudget implements TokenBudget {

        private boolean enabled = true;

        private boolean exhausted;

        private int asked;

        private final List<Long> charged = new ArrayList<>();

        private RuntimeException failure;

        @Override
        public boolean enabled() {
            return enabled;
        }

        @Override
        public boolean allows(Principal principal) {
            asked++;
            return !exhausted;
        }

        @Override
        public void charge(Principal principal, long tokens) {
            if (failure != null) {
                throw failure;
            }
            charged.add(tokens);
        }
    }
}
