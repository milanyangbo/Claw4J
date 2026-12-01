package io.github.claw4j.domain.port;

import io.github.claw4j.domain.principal.Principal;

/**
 * 账号级的额度：这个人今天还能不能用模型，用了多少（ADR-0059）。
 *
 * <p>为什么端口在 domain 而不是 agent：额度是"能不能"的一部分，与鉴权、审批同一层；
 * 而实现要落库（按人按天一行），库在 governance 那一侧。端口放 agent 的话，
 * 换一个编排实现就得把额度逻辑再抄一遍。
 *
 * <p>与另外三个"预算"的区别，名字里已经写清了：
 * <ul>
 *   <li>{@code PromptBudget} 是提示词的字符上限（上下文别撑爆）；</li>
 *   <li>{@code RetryBudget} 是一次失败最多重试几次；</li>
 *   <li>{@code ToolCallBudget} 是一轮最多调几次工具；</li>
 *   <li>本端口是<b>这个账号今天一共能用多少 token</b>。</li>
 * </ul>
 *
 * <p>失败姿势：{@link #allows} 在存储读不出来时必须<b>放行</b>，{@link #charge} 在写不进去时
 * 不能把异常抛给调用方。理由与审计同一条——管不住的失败姿势是"这一轮少记一笔"，
 * 不是"把用户的活停了"。哪一种都没能记下来，由调用方的计数器暴露，不靠这里静默。
 */
public interface TokenBudget {

    /**
     * 这套额度开了没有。
     *
     * <p>关着的时候 {@link #allows} 恒真、{@link #charge} 什么都不做。分开一个方法是为了让调用方
     * 能<b>一次都不碰存储</b>——没开额度的部署不该为此每轮多一次查询，也不该让
     * "拿不到 usage"的计数变成噪声。
     *
     * @return true 表示配了上限并且生效
     */
    boolean enabled();

    /**
     * 这个人今天还能不能用模型。
     *
     * @param principal 提问的人
     * @return false 表示今天已经到上限；读不到用量时必须是 true
     */
    boolean allows(Principal principal);

    /**
     * 记账：把这一轮真实用掉的 token 加上去。
     *
     * <p>实现必须是<b>累加</b>而不是"读出来加一遍再写回"：后者在并发下会用旧值覆盖新值，
     * 表现是额度凭空多出来，而额度最要紧的性质就是它只会变少。
     *
     * @param principal 用掉额度的人
     * @param tokens 这一轮的总量；{@code <= 0} 表示没有数，此时不记
     */
    void charge(Principal principal, long tokens);
}
