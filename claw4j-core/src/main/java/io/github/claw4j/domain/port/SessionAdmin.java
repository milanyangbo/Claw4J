package io.github.claw4j.domain.port;

/**
 * 会话的写入口：改名与删除。
 *
 * <p>与 {@link SessionQuery} 分开，不是因为它更大，而是因为两者的读者不同：列表与逐轮是"看"，
 * 改名与删除是"改"。混在一个接口里会让"只读入口"这句话（ADR-0029 的定性）失效，
 * 而失效的定性比多一个接口更贵——下一个读代码的人会以为 {@code SessionQuery} 的实现
 * 可以随便写。
 *
 * <p>归属判定与 {@code SessionQuery#conversation} 同一口径：不是你的会话与不存在，
 * 一律回 {@code false}，不告诉调用方"这个 id 存在"。
 */
public interface SessionAdmin {

    /**
     * 标题上限：侧栏一行放得下的字数。
     *
     * <p>超了由入口拒掉（400），不悄悄截断——悄悄截断的表现是"我改的名字少了一截"，
     * 而人以为自己改成功了。
     */
    int TITLE_MAX_LENGTH = 80;

    /**
     * 给一条会话改个显示名。
     *
     * <p>标题是"给人认的"，不是会话身份：改它不动 id、不动事件、不动归属。
     *
     * @param owner 归属键（{@code SessionKeys.ownerOf} 的输出）
     * @param sessionId 会话 id
     * @param title 新的显示名，调用方负责判长度与空白
     * @return true 改到了；false 没有这条会话，或者不是这个人的
     */
    boolean rename(String owner, String sessionId, String title);

    /**
     * 删掉一条会话。
     *
     * <p>删的是真数据：会话行与它的事件一起没，没有回收站。照 OpenClaw 的
     * {@code sessions.delete}——它的确认框原文就是"不可撤销"。
     *
     * @param owner 归属键
     * @param sessionId 会话 id
     * @return true 删掉了；false 没有这条会话，或者不是这个人的
     */
    boolean remove(String owner, String sessionId);
}
