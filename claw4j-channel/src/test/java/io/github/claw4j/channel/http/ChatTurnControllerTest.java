package io.github.claw4j.channel.http;

import io.github.claw4j.domain.port.AgentPort;
import io.github.claw4j.domain.port.InboundMessage;
import io.github.claw4j.domain.port.OutboundMessage;
import io.github.claw4j.domain.turn.TurnEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 提交与观察分开之后，三条端点各自的行为。
 *
 * <p>判的都是"错了不会报错"的那几件：提交是不是立刻返回（不返回就会占住请求线程）、
 * 同一会话是不是只跑一轮（跑两轮事件就交错了）、订阅断了有没有退订（不退就天天往死连接上写）、
 * 取消能不能停到模型调用（停不到就等于按钮没用）。
 */
class ChatTurnControllerTest {

    private final ExecutorService pool = Executors.newFixedThreadPool(2);

    private final ChatEventBus bus = new ChatEventBus();

    @AfterEach
    void shutdown() {
        pool.shutdownNow();
    }

    @Test
    @DisplayName("提交立刻返回 202，模型还在跑")
    void sendReturnsBeforeTheRunFinishes() {
        BlockingAgent agent = new BlockingAgent();
        ChatTurnController controller = controller(agent);

        long startedAt = System.nanoTime();
        ResponseEntity<ChatTurnController.SendResponse> response =
                controller.send(new HttpChatController.AskRequest("帮我改这段代码"), "u-1", null);
        Duration took = Duration.ofNanos(System.nanoTime() - startedAt);

        assertEquals(HttpStatus.ACCEPTED, response.getStatusCode());
        assertEquals("started", response.getBody().status());
        assertTrue(took.toSeconds() < 2, "提交不能等模型跑完，等了就占住请求线程：" + took);

        agent.release.countDown();
    }

    @Test
    @DisplayName("同一会话已经有一轮在跑：第二次提交回 409，不是再开一轮")
    void secondSendIsRejectedWhileRunning() {
        BlockingAgent agent = new BlockingAgent();
        ChatTurnController controller = controller(agent);

        controller.send(new HttpChatController.AskRequest("第一句"), "u-1", null);
        ResponseEntity<ChatTurnController.SendResponse> second =
                controller.send(new HttpChatController.AskRequest("第二句"), "u-1", null);

        assertEquals(HttpStatus.CONFLICT, second.getStatusCode());
        assertEquals("running", second.getBody().status());

        agent.release.countDown();
    }

    @Test
    @DisplayName("订阅先给快照，之后才是增量；连接断了就退订，不再往死连接上写")
    void eventsGiveSnapshotThenDeltasAndStopOnClose() {
        BlockingAgent agent = new BlockingAgent();
        ChatTurnController controller = controller(agent);
        String chatRef = controller.send(new HttpChatController.AskRequest("跑个长任务"), "u-1", null)
                .getBody().chatId();

        RecordingEmitter emitter = (RecordingEmitter) controller.events("u-1", null);
        assertEquals(1, emitter.sends.get(), "连上来第一条必须是快照，否则客户端不知道这一轮在不在跑");

        bus.emit(chatRef, TurnEvent.TEXT_DELTA, "第一段", null);
        assertEquals(2, emitter.sends.get());

        emitter.completeFromContainer();
        bus.emit(chatRef, TurnEvent.TEXT_DELTA, "断了之后不该再写", null);
        assertEquals(2, emitter.sends.get(), "连接没了必须退订，否则这个会话每条事件都往死连接上写一次");

        agent.release.countDown();
    }

    @Test
    @DisplayName("停：有活动的一轮回 204 并把取消传到模型调用，没有就 404")
    void abortStopsTheRunOrSaysThereIsNone() {
        BlockingAgent agent = new BlockingAgent();
        ChatTurnController controller = controller(agent);

        assertEquals(HttpStatus.NOT_FOUND, controller.abort("u-1", null).getStatusCode(),
                "没有在跑的时候静默成功，会让「停」这个按钮看起来生效了");

        controller.send(new HttpChatController.AskRequest("跑个长任务"), "u-1", null);
        // 必须等它真的开跑再取消。提交之后、任务上线程之前就取消的话，"没有线程可打断"是正确行为，
        // 而这条用例要验的是"正在跑的时候点停"——两者混在一起，用例会偶尔绿。
        assertTrue(agent.awaitStarted(), "模型调用没开跑，这条用例就验不到取消");
        assertEquals(HttpStatus.NO_CONTENT, controller.abort("u-1", null).getStatusCode());

        assertTrue(agent.awaitInterrupted(), "取消没传到模型调用，等于按钮没用");
    }

    @Test
    @DisplayName("跑完要回到空闲：收尾之后快照是 idle，能再开一轮")
    void finishesAndReturnsToIdle() throws InterruptedException {
        BlockingAgent agent = new BlockingAgent();
        ChatTurnController controller = controller(agent);
        ResponseEntity<ChatTurnController.SendResponse> accepted =
                controller.send(new HttpChatController.AskRequest("跑完它"), "u-1", null);
        String chatRef = accepted.getBody().chatId();

        agent.release.countDown();
        long deadline = System.currentTimeMillis() + 3_000;
        while (System.currentTimeMillis() < deadline
                && !TurnEvent.IDLE.equals(bus.snapshot(chatRef).text())) {
            Thread.sleep(20);
        }

        assertEquals(TurnEvent.IDLE, bus.snapshot(chatRef).text(), "跑完必须回到空闲，否则这个会话再也提交不了");
        assertNotNull(controller.send(new HttpChatController.AskRequest("再来一句"), "u-1", null).getBody());
    }

    private ChatTurnController controller(AgentPort agent) {
        HttpChannelProperties properties = new HttpChannelProperties();
        properties.setUsers(Set.of("u-1"));
        return new ChatTurnController(new HttpChatChannel(agent, pool), bus,
                new HttpPrincipalResolver(properties), properties) {
            @Override
            SseEmitter emitterFor(long timeoutMillis) {
                return new RecordingEmitter();
            }
        };
    }

    /** 记下"往这条连接写了几次"，并能按容器的顺序手动触发三个回调。 */
    private static final class RecordingEmitter extends SseEmitter {

        private final AtomicInteger sends = new AtomicInteger();

        private Runnable onCompletion;

        RecordingEmitter() {
            super(60_000L);
        }

        @Override
        public void send(SseEventBuilder builder) {
            sends.incrementAndGet();
        }

        @Override
        public void onCompletion(Runnable callback) {
            this.onCompletion = callback;
        }

        @Override
        public void onTimeout(Runnable callback) {
            // 不用：这条用例只验"连接正常结束"那一路
        }

        @Override
        public void onError(Consumer<Throwable> callback) {
            // 同上
        }

        void completeFromContainer() {
            if (onCompletion != null) {
                onCompletion.run();
            }
        }
    }

    /** 一直卡在等待上，直到被放行或被中断——用来证明"提交没等它"。 */
    private static final class BlockingAgent implements AgentPort {

        private final CountDownLatch started = new CountDownLatch(1);

        private final CountDownLatch release = new CountDownLatch(1);

        private final AtomicBoolean interrupted = new AtomicBoolean();

        @Override
        public OutboundMessage reply(InboundMessage message) {
            throw new UnsupportedOperationException("这条用例只走流式");
        }

        @Override
        public void stream(InboundMessage message, Consumer<OutboundMessage> onChunk) {
            started.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException stop) {
                interrupted.set(true);
                Thread.currentThread().interrupt();
                return;
            }
            onChunk.accept(OutboundMessage.chunk(message.chatId(), "开头"));
            onChunk.accept(OutboundMessage.of(message.chatId(), ""));
        }

        boolean awaitStarted() {
            try {
                return started.await(3, TimeUnit.SECONDS);
            } catch (InterruptedException stop) {
                Thread.currentThread().interrupt();
                return false;
            }
        }

        boolean awaitInterrupted() {
            long deadline = System.currentTimeMillis() + 3_000;
            while (System.currentTimeMillis() < deadline && !interrupted.get()) {
                Thread.onSpinWait();
            }
            return interrupted.get();
        }
    }
}
