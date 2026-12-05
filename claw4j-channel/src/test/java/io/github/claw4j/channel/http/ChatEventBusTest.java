package io.github.claw4j.channel.http;

import io.github.claw4j.domain.turn.TurnEvent;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 总线的三条语义：一份事件发给所有订阅者、序号在会话内单调、一个会话只能有一轮。
 *
 * <p>不测"事件内容长什么样"——那是控制器的事。这里错的话症状都一样：看的人少收几块、
 * 或者收到顺序乱了，而服务端一声不响。
 */
class ChatEventBusTest {

    private static final String CHAT = "http:u-1";

    @Test
    @DisplayName("同一条事件发给所有订阅者")
    void everySubscriberGetsTheSameDeltas() {
        ChatEventBus bus = new ChatEventBus();
        List<TurnEvent> first = new CopyOnWriteArrayList<>();
        List<TurnEvent> second = new CopyOnWriteArrayList<>();
        bus.subscribe(CHAT, first::add);
        bus.subscribe(CHAT, second::add);

        bus.emit(CHAT, TurnEvent.TEXT_DELTA, "第一段", null);
        bus.emit(CHAT, TurnEvent.TEXT_DELTA, "第二段", null);

        assertEquals(2, first.size());
        assertEquals(2, second.size());
        assertEquals("第二段", second.get(1).text());
    }

    @Test
    @DisplayName("序号在会话内单调，跨会话各算各的")
    void seqIsMonotonicPerChat() {
        ChatEventBus bus = new ChatEventBus();
        List<TurnEvent> mine = new CopyOnWriteArrayList<>();
        List<TurnEvent> other = new CopyOnWriteArrayList<>();
        bus.subscribe(CHAT, mine::add);
        bus.subscribe("http:u-2", other::add);

        bus.emit(CHAT, TurnEvent.TEXT_DELTA, "a", null);
        bus.emit(CHAT, TurnEvent.TEXT_DELTA, "b", null);
        bus.emit("http:u-2", TurnEvent.TEXT_DELTA, "c", null);

        assertEquals(List.of(1L, 2L), mine.stream().map(TurnEvent::seq).toList());
        assertEquals(List.of(1L), other.stream().map(TurnEvent::seq).toList(),
                "另一个会话不该被前一个会话的序号推着走");
    }

    @Test
    @DisplayName("一个会话只能有一轮：第二次 begin 拿不到，收工之后可以再开")
    void secondBeginIsRefusedUntilTheFirstEnds() {
        ChatEventBus bus = new ChatEventBus();

        assertNotNull(bus.begin(CHAT));
        assertNull(bus.begin(CHAT), "已经有一轮在跑时，第二轮的把手必须是 null");
        bus.end(CHAT);
        assertNotNull(bus.begin(CHAT), "上一轮收工之后要能再开");
    }

    @Test
    @DisplayName("一个订阅者写不出去，不影响别人收")
    void brokenSubscriberDoesNotStarveOthers() {
        ChatEventBus bus = new ChatEventBus();
        List<TurnEvent> healthy = new CopyOnWriteArrayList<>();
        bus.subscribe(CHAT, event -> {
            throw new IllegalStateException("这条连接早断了");
        });
        bus.subscribe(CHAT, healthy::add);

        bus.emit(CHAT, TurnEvent.TEXT_DELTA, "还得发出去", null);

        assertEquals(1, healthy.size(), "一个订阅者抛异常，别人不能跟着收不到");
    }

    @Test
    @DisplayName("快照：没在跑就是 idle，在跑就带阶段与开始时刻")
    void snapshotTellsIdleOrPhase() {
        ChatEventBus bus = new ChatEventBus();
        TurnEvent idle = bus.snapshot(CHAT);
        assertEquals(TurnEvent.RUN_SNAPSHOT, idle.type());
        assertEquals(TurnEvent.IDLE, idle.text());
        assertEquals(0L, idle.seq(), "快照不参与事件排序，序号固定 0");

        ChatEventBus.Run run = bus.begin(CHAT);
        assertEquals(TurnEvent.PHASE_STARTING, bus.snapshot(CHAT).text());
        bus.emit(CHAT, TurnEvent.TEXT_DELTA, "开了", null);
        assertEquals(TurnEvent.PHASE_EXECUTING, bus.snapshot(CHAT).text(),
                "出了第一块正文之后就不是启动态了");
        assertEquals(run.startedAt(), bus.snapshot(CHAT).at(), "快照的时刻是这一轮开始的时刻，前端拿它算计时");
    }

    @Test
    @DisplayName("退订之后不再收到")
    void closedSubscriptionStopsReceiving() {
        ChatEventBus bus = new ChatEventBus();
        List<TurnEvent> received = new CopyOnWriteArrayList<>();
        ChatEventBus.Subscription subscription = bus.subscribe(CHAT, received::add);

        bus.emit(CHAT, TurnEvent.TEXT_DELTA, "在", null);
        subscription.close();
        bus.emit(CHAT, TurnEvent.TEXT_DELTA, "不在", null);

        assertEquals(1, received.size());
        assertTrue(received.get(0).text().equals("在"));
        assertFalse(received.stream().anyMatch(event -> "不在".equals(event.text())));
    }
}
