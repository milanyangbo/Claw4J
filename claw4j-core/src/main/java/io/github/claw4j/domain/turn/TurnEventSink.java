package io.github.claw4j.domain.turn;

/**
 * 发布会话事件的口子。
 *
 * <p>放在 domain：通道要发，Agent 侧（工具调用那一路）也要发，而这两边互不依赖（ADR-0010）。
 * 谁实现它由 app 层接线，本接口不知道有没有人在听。
 *
 * <p>只给了"发一条"这一个动作，没有查询、没有回放：事件是观察窗口，不是存储。
 *
 * @see TurnEvent 类型与字段
 */
public interface TurnEventSink {

    /**
     * 发一条。
     *
     * <p>实现必须保证：没有订阅者时什么都不发生，而且不抛异常——**没人看不能变成这一轮的失败**。
     *
     * @param chatId 会话标识
     * @param type 事件类型，见 {@link TurnEvent} 的常量
     * @param text 正文，可为空串
     * @param executionId 这一轮的编号，可为 null
     */
    void emit(String chatId, String type, String text, String executionId);
}
