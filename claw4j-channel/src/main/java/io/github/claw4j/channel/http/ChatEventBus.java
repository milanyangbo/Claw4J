package io.github.claw4j.channel.http;

import io.github.claw4j.domain.turn.TurnEvent;
import io.github.claw4j.domain.turn.TurnEventSink;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * 一个会话的事件总线：谁在看，谁就订阅；发的人只管发。
 *
 * <p>它是 ADR-0072 缺的那一半。那一半判了"任务的生命周期不绑在连接上"，但没给"断了的连接怎么
 * 再看回来"——因为当时能看的只有已经落定的消息。现在多一条：**会话级的事件流**。形状照 OpenClaw
 * 的 Control UI：订阅是按会话的（选中的会话与待发箱各自持有订阅），断线只重连、不重放写操作。
 *
 * <p>**不存历史。** 事件发完就没了，订阅者晚到只能从快照看"现在什么状态"，看不到之前流过去的那半句。
 * 要存就得每个 token 写一次库，量级不对；而"断线之后前半句没了"是可以接受的代价，
 * 结论仍在 {@code ai_session_event} 里（ADR-0072 裁决一）。
 *
 * <p>现在只有 HTTP 通道用它。第二个通道要用时再决定搬去哪，别提前抽一个"通用基础设施"出来。
 */
public class ChatEventBus implements TurnEventSink {

    private static final Logger log = LoggerFactory.getLogger(ChatEventBus.class);

    private final ConcurrentMap<String, Session> sessions = new ConcurrentHashMap<>();

    /**
     * 开一轮。已经有了就返回 {@code null}，由调用方决定回什么码。
     *
     * <p>一个会话同一时刻只跑一轮。理由不是性能，是"看得懂"：两条并行的流在同一个会话里，
     * 事件交错着来，人分不清哪句是哪一轮的，而 transcript 那边本来就是按顺序一前一后写的。
     *
     * @param chatId 会话标识
     * @return 这一轮的把手；已经有活动的一轮时为 {@code null}
     */
    public Run begin(String chatId) {
        Session session = session(chatId);
        synchronized (session) {
            if (session.current != null) {
                return null;
            }
            Run run = new Run(Instant.now());
            session.current = run;
            return run;
        }
    }

    /**
     * 收工。幂等：一轮结束会走两次（收到结束帧一次，future 收尾一次）。
     *
     * @param chatId 会话标识
     */
    public void end(String chatId) {
        Session session = sessions.get(chatId);
        if (session == null) {
            return;
        }
        synchronized (session) {
            session.current = null;
        }
    }

    /**
     * 停掉这个会话正在跑的那一轮。
     *
     * <p>对应 OpenClaw 的 {@code chat.abort {sessionKey}}：按会话停，不需要客户端记住 run 的编号。
     *
     * @param chatId 会话标识
     * @return 真的发出了取消为真；没有活动的一轮为假（调用方据此回 404，不静默成功）
     */
    public boolean abort(String chatId) {
        Session session = sessions.get(chatId);
        Run run = session == null ? null : session.current;
        return run != null && run.abort();
    }

    /**
     * 订阅。返回的把手负责退订，连接断了必须调，否则这个会话的每条事件都会往一条死连接上写。
     *
     * @param chatId 会话标识
     * @param listener 收到事件时调；抛异常只会断掉它自己，别人照收
     * @return 退订把手
     */
    public Subscription subscribe(String chatId, Consumer<TurnEvent> listener) {
        Session session = session(chatId);
        session.listeners.add(listener);
        return () -> session.listeners.remove(listener);
    }

    /**
     * 订阅建立时先给对方的那一条。
     *
     * <p>{@code seq} 是 0：它不属于事件序列，只是"此刻的状态"。客户端不该拿它去和增量比先后。
     *
     * @param chatId 会话标识
     * @return 状态快照
     */
    public TurnEvent snapshot(String chatId) {
        Session session = sessions.get(chatId);
        Run run = session == null ? null : session.current;
        if (run == null) {
            return new TurnEvent(chatId, 0L, TurnEvent.RUN_SNAPSHOT, TurnEvent.IDLE, null, Instant.now());
        }
        return new TurnEvent(chatId, 0L, TurnEvent.RUN_SNAPSHOT, run.phase(), null, run.startedAt());
    }

    @Override
    public void emit(String chatId, String type, String text, String executionId) {
        Session session = session(chatId);
        if (TurnEvent.TEXT_DELTA.equals(type)) {
            Run run = session.current;
            if (run != null) {
                run.executing();
            }
        }
        TurnEvent event = new TurnEvent(chatId, session.seq.incrementAndGet(), type, text, executionId, Instant.now());
        List<Consumer<TurnEvent>> listeners = List.copyOf(session.listeners);
        for (Consumer<TurnEvent> listener : listeners) {
            try {
                listener.accept(event);
            } catch (RuntimeException broken) {
                // 一条断掉的连接不该让别人收不到。这里吞掉是刻意的：写不出去由它自己的 onError 处理，
                // 而这行 DEBUG 是唯一能证明"当时有人没收到的"痕迹。
                log.debug("会话事件的订阅者写不出去，跳过这一条，chatId={} type={}", chatId, type, broken);
            }
        }
    }

    private Session session(String chatId) {
        return sessions.computeIfAbsent(chatId == null ? "" : chatId, ignored -> new Session());
    }

    /** 一个会话的状态：序号、订阅者、当前那一轮。 */
    private static final class Session {

        private final AtomicLong seq = new AtomicLong();

        private final CopyOnWriteArrayList<Consumer<TurnEvent>> listeners = new CopyOnWriteArrayList<>();

        private volatile Run current;
    }

    /**
     * 一轮的把手：什么时候开始的、现在到哪一步、怎么停。
     *
     * <p>取消钩子是后绑的：提交任务之后才拿得到 {@code CompletableFuture}。所以 {@link #bind} 要处理
     * "绑之前就已经被停掉"这个窗口——那一轮已经开跑了却没人停，比没停更糟。
     */
    public static final class Run {

        private final Instant startedAt;

        private volatile String phase = TurnEvent.PHASE_STARTING;

        private volatile Runnable abort;

        private volatile boolean aborted;

        private Run(Instant startedAt) {
            this.startedAt = startedAt;
        }

        public Instant startedAt() {
            return startedAt;
        }

        public String phase() {
            return phase;
        }

        void executing() {
            phase = TurnEvent.PHASE_EXECUTING;
        }

        /**
         * 绑取消钩子。
         *
         * @param abort 取消这一轮的动作（通常是 {@code future.cancel(true)}）
         */
        public void bind(Runnable abort) {
            this.abort = abort;
            if (aborted) {
                abort.run();
            }
        }

        /**
         * 停。
         *
         * @return 有钩子并且跑了为真；还没绑上钩子时为假
         */
        public boolean abort() {
            aborted = true;
            Runnable hook = abort;
            if (hook == null) {
                return false;
            }
            hook.run();
            return true;
        }
    }

    /** 退订把手。 */
    public interface Subscription extends AutoCloseable {

        @Override
        void close();
    }
}
