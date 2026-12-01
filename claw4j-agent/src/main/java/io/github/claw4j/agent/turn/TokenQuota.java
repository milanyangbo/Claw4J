package io.github.claw4j.agent.turn;

import io.github.claw4j.domain.port.TokenBudget;
import io.github.claw4j.domain.principal.Principal;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;

import java.util.Optional;

/**
 * 账号级 token 额度在轮边界上的两个动作：进门先问、出门再扣（ADR-0059）。
 *
 * <p>为什么扣在轮边界而不是模型层：框架的 {@code ToolCallingAdvisor} 用 {@code UsageAccumulator}
 * 把一次工具循环里每一轮的 usage 累加进<b>最终那条 {@code ChatResponse}</b>（同步与流式同一套），
 * 所以这里拿到的那一份就是这一轮的总账。反过来在模型层记，身份拿不到——{@code toolContext}
 * 活在 {@code ChatClientRequest} 里，不随 {@code ChatOptions} 走到 {@code ChatModel}。
 *
 * <p>为什么撞线只回一句话、不抛异常：抛出去会被通道当 500，用户看到的是"系统坏了"，
 * 而他需要知道的是"今天用完了"。与 {@link ConversationLane#BUSY_REPLY} 同一个形状——
 * 拒绝也是一种回答。
 *
 * <p>拿不到 usage 时<b>不扣也不猜</b>：假模型、部分兼容实现、流式没开 {@code include_usage}
 * 都会给 0。记 0 等于说"这一轮没花钱"，估算会让账单口径不可信。这一类单独计数
 * （{@link #UNMEASURED}），额度到得晚一点，但每一笔都是真的。
 */
public final class TokenQuota {

    /**
     * 撞线时交给用户的那句话。文案只此一份，同步与流式都原样发它。
     *
     * <p>不说"按自然日重置"：窗口的边界是 {@code claw4j.quota.at-hour}（默认凌晨 4 点）+ 时区
     * 读时算的，不是零点。这句话是用户唯一看得见的东西，它说错了，用户会等到零点再来一次，
     * 而那时额度还没换。
     */
    public static final String OVER_QUOTA_REPLY =
            "当前的模型用量已经到上限了，这一轮没有调用模型。额度会按部署配置的时段重置，"
                    + "到点后可以继续；什么时候重置、或者觉得这是误判，找管理员。";

    /** 没有 usage 的那一轮。它不是错误，但必须看得见——否则"额度为什么不涨"没有答案。 */
    public static final String UNMEASURED = "claw4j.quota.unmeasured";

    /** 记账没写进去的那一轮。 */
    public static final String ERRORS = "claw4j.quota.errors";

    private static final Logger log = LoggerFactory.getLogger(TokenQuota.class);

    private final TokenBudget budget;

    private final MeterRegistry registry;

    /**
     * @param budget 额度端口，必填；没配上限时它的 {@code enabled()} 为 false
     * @param registry 指标出口，可为 null（测试与裁剪部署）
     */
    public TokenQuota(TokenBudget budget, MeterRegistry registry) {
        this.budget = budget;
        this.registry = registry;
    }

    /**
     * 这一轮还开不开得起来。
     *
     * <p>额度没开时一次存储都不碰：没配上限的部署不该为此每轮多一次查询。
     *
     * @param principal 提问的人
     * @return 撞线时是那句固定话术；还能用是 empty
     */
    public Optional<String> refuse(Principal principal) {
        if (principal == null || !budget.enabled() || budget.allows(principal)) {
            return Optional.empty();
        }
        log.info("今天的 token 额度用完，这一轮没有调模型：user={}", principal.userId());
        count(TurnSlots.REJECTED, "reason", "quota");
        return Optional.of(OVER_QUOTA_REPLY);
    }

    /**
     * 把这一轮真实用掉的 token 记上。
     *
     * @param principal 用掉额度的人
     * @param response 这一轮的最终响应，可为 null（命令类回执、失败）
     */
    public void charge(Principal principal, ChatResponse response) {
        if (principal == null || !budget.enabled()) {
            return;
        }
        long tokens = tokensOf(response);
        if (tokens <= 0) {
            // 不是 0 花费，是"没有数"。两者在账单上差得很远，所以分开计数。
            count(UNMEASURED, null, null);
            return;
        }
        try {
            budget.charge(principal, tokens);
        }
        catch (RuntimeException failure) {
            // 账写不进去不该把这一轮的回答一起带走（与审计同一个判断）。
            log.warn("token 记账失败，这一轮少记一笔：user={} tokens={}", principal.userId(), tokens, failure);
            count(ERRORS, null, null);
        }
    }

    /**
     * 一条响应报了多少 token。
     *
     * <p>只算 prompt + completion：缓存读在多数厂商的 {@code prompt_tokens} 里已经包含，
     * 再单独加一遍会重复；缓存写只有 Anthropic 那类会计费，取不到就不算。
     *
     * @param response 模型响应，可为 null
     * @return 总量；拿不到 usage 时是 0
     */
    static long tokensOf(ChatResponse response) {
        if (response == null || response.getMetadata() == null) {
            return 0;
        }
        Usage usage = response.getMetadata().getUsage();
        if (usage == null) {
            return 0;
        }
        return sum(usage.getPromptTokens()) + sum(usage.getCompletionTokens());
    }

    private static long sum(Integer amount) {
        return amount == null ? 0 : amount;
    }

    private void count(String name, String tagKey, String tagValue) {
        if (registry == null) {
            return;
        }
        Counter.Builder builder = Counter.builder(name);
        if (tagKey != null) {
            builder = builder.tag(tagKey, tagValue);
        }
        builder.register(registry).increment();
    }
}
