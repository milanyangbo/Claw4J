package io.github.claw4j.app;

import io.github.claw4j.agent.session.SessionVisibility;

import java.util.Set;

/**
 * 启动期自洽校验：{@code visibility=all} 而多人可及就起不来（ADR-0066 票 05）。
 *
 * <p>{@code all} 的语义是「能召回全部会话，含别人的」。单用户部署这是便利；一旦这个进程能被多个人
 * 敲到，它就把别人的对话内容交给每一个提问者。这条风险以前只有一条 INFO 日志，而
 * {@code dm-scope} 那侧同类风险是硬失败（ADR-0032）——两处形状不一致。
 *
 * <p>判据与 {@code dm-scope} 共用同一份并集（所有已启用通道准入名单），{@code *} 按人数未知算，
 * 取严的一侧。
 */
final class SessionVisibilityGuard {

    private SessionVisibilityGuard() {
    }

    /**
     * 判定本身。抽成静态方法是为了不靠容器也能验。
     *
     * @param visibility 会话可见性生效值
     * @param admitted   所有已启用通道准入名单的并集
     * @throws IllegalStateException 可见性是 {@code all} 而多人可及
     */
    static void verify(SessionVisibility visibility, Set<String> admitted) {
        if (visibility != SessionVisibility.ALL || admitted.isEmpty()) {
            return;
        }
        if (admitted.contains("*") || admitted.size() > 1) {
            throw new IllegalStateException("claw4j.tools.sessions.visibility=" + visibility.key()
                    + "，而准入名单里是 " + admitted + "。这等于把别人的会话内容交给每一个提问者："
                    + "recall_session 会跨用户召回，只读账号也一样。"
                    + "把 visibility 改成 self（或 tree / agent），或把 users 收成一个人。");
        }
    }
}
