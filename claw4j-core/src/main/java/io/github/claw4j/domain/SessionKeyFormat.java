package io.github.claw4j.domain;

/**
 * 会话键的格式常量。只有键形本身，没有解析逻辑——那在 {@code SessionKeys} 里。
 *
 * <p><b>为什么键形要放在 core</b>（ADR-0057）：认键形的读者不止会话那一层。审批闸要判
 * 「这条审批是不是定时任务发起的」，它读的就是键前缀；而审批搬进 `claw4j-governance` 之后
 * 不认识 agent 的 `SessionKeys`。把键形提到 core，两边引用同一份定义——分开写两份字面量的
 * 表现是：改了前缀之后审批忽然开始给定时任务弹卡片，而日志里一个字都不说。
 *
 * <p>只放常量，不放判断：认哪一类键、怎么改键，仍然归 {@code SessionKeys}。
 */
public final class SessionKeyFormat {

    /**
     * 定时任务发起的那一类会话键的前缀。
     *
     * <p>OpenClaw 也是按键形认这一类（{@code resolveEventSessionKey}，
     * {@code src/routing/session-key.ts}），不由「哪个字段为空」推断。
     */
    public static final String CRON_PREFIX = "cron:";

    /**
     * 会话键的用户命名空间前缀：{@code claw4j:user:<owner>:<peer>}。
     *
     * <p>与 {@link #CRON_PREFIX} 同一个理由（ADR-0057）：认键形的读者不止会话那一层。HTTP 通道
     * 要从会话 id 里把"这段话该发到哪"还原出来给页面用，它不认识 agent 模块的 {@code SessionKeys}。
     * 两边引用同一份字面量，改前缀时不会出现"页面照旧发到旧形状的键上、聊出一段新会话"。
     */
    public static final String USER_PREFIX = "claw4j:user:";

    private SessionKeyFormat() {
    }
}
