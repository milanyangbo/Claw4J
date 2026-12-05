package io.github.claw4j.channel.http;

import io.github.claw4j.domain.port.InboundMessage;
import io.github.claw4j.domain.port.OutboundMessage;
import io.github.claw4j.domain.turn.TurnEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 一个会话的事件流：提交与观察分开。
 *
 * <p>{@code /api/chat/stream} 把"提交"和"看结果"绑在一次请求上——请求断了，这一轮就没有第二个
 * 入口。OpenClaw 不是这么做的：它的 {@code chat.send} 立刻确认，回答走会话级事件，客户端重连
 * 只是重新订阅，读历史走 transcript。这个控制器补的就是那一层。
 *
 * <p>三条端点：
 * <ul>
 *   <li>{@code POST /send}：提交，202 立刻返回，任务在 {@code claw4jStreamExecutor} 上跑；</li>
 *   <li>{@code GET /events}：SSE 订阅，先给一条 {@code run.snapshot}，之后是这一轮的增量；</li>
 *   <li>{@code POST /abort}：按会话停掉正在跑的那一轮。</li>
 * </ul>
 *
 * <p><b>断线重连看到的是"现在"，不是"从头"</b>：事件流不存历史，断线期间流过去的那几块补不回来。
 * 能补的只有已经落定的消息（{@code GET /api/sessions/{id}/messages}）。要连"前半句"一起补，
 * 就得每个 token 写一次库，量级不对（ADR-0072 裁决一）。
 *
 * <p>与 {@link HttpChatController} 并存：后者那三个端点一个字没改，它那 10 条用例正好是
 * "新能力没把旧路径带偏"的回归网。
 */
@RestController
@RequestMapping("/api/chat")
public class ChatTurnController {

    private static final Logger log = LoggerFactory.getLogger(ChatTurnController.class);

    private final HttpChatChannel channel;

    private final ChatEventBus bus;

    private final HttpPrincipalResolver principalResolver;

    private final HttpChannelProperties properties;

    public ChatTurnController(HttpChatChannel channel,
                              ChatEventBus bus,
                              HttpPrincipalResolver principalResolver,
                              HttpChannelProperties properties) {
        this.channel = channel;
        this.bus = bus;
        this.principalResolver = principalResolver;
        this.properties = properties;
    }

    /**
     * 提交一轮，立刻返回。
     *
     * <p>任务本身已经在业务线程池上（{@link HttpChatChannel#stream} 是异步的），所以这里不需要
     * 再套一层线程；返回的 202 意思是"收下了"，不是"答完了"。
     *
     * @param request 这一轮说的话与通知策略
     * @param user 请求头里的用户标识，缺失即 401
     * @param chatId 请求头里的会话标识
     * @return 202 已提交；409 这个会话已经有一轮在跑；503 线程池满了
     */
    @PostMapping(path = "/send", consumes = MediaType.APPLICATION_JSON_VALUE,
            produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<SendResponse> send(@RequestBody HttpChatController.AskRequest request,
                                             @RequestHeader(value = HttpPrincipalResolver.USER_HEADER, required = false) String user,
                                             @RequestHeader(value = HttpPrincipalResolver.CHAT_ID_HEADER, required = false) String chatId) {
        InboundMessage inbound = ChatInbound.of(principalResolver, request, user, chatId);
        String chatRef = inbound.chatId();

        ChatEventBus.Run run = bus.begin(chatRef);
        if (run == null) {
            // 409 而不是 429：不是整机忙，是这个会话忙。调用方能据此决定"等一会儿"还是"换个会话"。
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(new SendResponse(chatRef, "running"));
        }

        bus.emit(chatRef, TurnEvent.RUN_STARTED, "", null);
        CompletableFuture<Void> agent;
        try {
            agent = channel.stream(inbound, chunk -> publish(chatRef, chunk));
        } catch (RejectedExecutionException overloaded) {
            bus.end(chatRef);
            bus.emit(chatRef, TurnEvent.RUN_FAILED, "线程池已满，这一轮没有开始", null);
            log.warn("流式线程池已满，拒绝 chatId={}", chatRef);
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(new SendResponse(chatRef, "rejected"));
        }

        run.bind(() -> agent.cancel(true));
        agent.whenComplete((ignored, error) -> {
            // 结束帧已经发过 run.finished 的话这里只负责收工，不重复发
            if (error != null && !(error instanceof CancellationException)) {
                log.warn("流式回答失败，chatId={}", chatRef, error);
                bus.emit(chatRef, TurnEvent.RUN_FAILED, reasonOf(error), null);
            }
            bus.end(chatRef);
        });

        return ResponseEntity.accepted().body(new SendResponse(chatRef, "started"));
    }

    /**
     * 订阅这个会话的事件。
     *
     * <p>先订阅、再发快照：反过来的话，这两步之间产生的事件会永久丢掉——而丢掉的那几块正是
     * 用户最想看的开头。代价是极小的窗口内可能出现"增量先到、快照后到"，所以快照的 {@code seq}
     * 固定是 0，客户端按"快照只定状态、不参与排序"处理。
     *
     * @param user 请求头里的用户标识
     * @param chatId 请求头里的会话标识
     * @return SSE 流；没有活动的一轮时第一条就是 {@code run.snapshot / idle}
     */
    @GetMapping(path = "/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter events(
            @RequestHeader(value = HttpPrincipalResolver.USER_HEADER, required = false) String user,
            @RequestHeader(value = HttpPrincipalResolver.CHAT_ID_HEADER, required = false) String chatId) {
        var principal = principalResolver.resolve(user);
        String chatRef = principalResolver.chatId(principal.userId(), chatId);

        SseEmitter emitter = emitterFor(properties.getStreamTimeout().toMillis());
        AtomicBoolean open = new AtomicBoolean(true);
        AtomicReference<ChatEventBus.Subscription> subscription = new AtomicReference<>();

        subscription.set(bus.subscribe(chatRef, event -> {
            if (!open.get()) {
                return;
            }
            try {
                emitter.send(SseEmitter.event().data(event, MediaType.APPLICATION_JSON));
            } catch (Exception broken) {
                // 连接没了。退订一定要做：不退的话这个会话往后每条事件都会往死连接上写一次。
                open.set(false);
                ChatEventBus.Subscription current = subscription.get();
                if (current != null) {
                    current.close();
                }
            }
        }));

        // 订阅超时与流式超时借同一个数：都是"这条连接最长挂多久"。到点关掉，客户端自动重连，
        // 重连之后又是一条新的快照——这比在服务端维持一条永不超时的连接更省事，也更接近
        // OpenClaw 的"重连就重新对齐"。
        emitter.onTimeout(() -> close(open, subscription));
        emitter.onError(ignored -> close(open, subscription));
        emitter.onCompletion(() -> close(open, subscription));

        sendSnapshot(emitter, open, bus.snapshot(chatRef));
        return emitter;
    }

    /**
     * 停掉这个会话正在跑的那一轮。
     *
     * @param user 请求头里的用户标识
     * @param chatId 请求头里的会话标识
     * @return 204 已发出取消；404 这个会话没有活动的一轮
     */
    @PostMapping(path = "/abort")
    public ResponseEntity<Void> abort(
            @RequestHeader(value = HttpPrincipalResolver.USER_HEADER, required = false) String user,
            @RequestHeader(value = HttpPrincipalResolver.CHAT_ID_HEADER, required = false) String chatId) {
        var principal = principalResolver.resolve(user);
        String chatRef = principalResolver.chatId(principal.userId(), chatId);
        if (!bus.abort(chatRef)) {
            // 不静默成功：静默成功会让"停"这个按钮看起来生效了，其实什么都没停
            return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        }
        return ResponseEntity.noContent().build();
    }

    /**
     * 造这一条连接的 emitter。
     *
     * <p>抽成方法是为了让用例能接管连接的生命周期（与 {@code HttpChatController#bindLifecycle}
     * 同一个理由）：不然"连接断了要退订"这件事只能靠起 servlet 容器验，而它错了没有任何报错——
     * 服务端只会安安静静地往一条死连接上写。
     *
     * @param timeoutMillis 这条订阅最长挂多久
     * @return 新的 emitter
     */
    SseEmitter emitterFor(long timeoutMillis) {
        return new SseEmitter(timeoutMillis);
    }

    /**
     * 把 Agent 吐出的一块转成事件。
     *
     * <p>结束帧同时是"这一轮完了"的信号（{@code AgentPort} 的契约），所以 {@code run.finished}
     * 在这里发，响应体那边不再发第二遍——两套结束信号并存，下一个读这段代码的人必然踩一个。
     */
    private void publish(String chatRef, OutboundMessage chunk) {
        if (chunk.finalChunk()) {
            bus.emit(chatRef, TurnEvent.RUN_FINISHED, chunk.text(), chunk.executionId());
            return;
        }
        if (chunk.text() != null && !chunk.text().isEmpty()) {
            bus.emit(chatRef, TurnEvent.TEXT_DELTA, chunk.text(), chunk.executionId());
        }
    }

    private static void sendSnapshot(SseEmitter emitter, AtomicBoolean open, TurnEvent snapshot) {
        if (!open.get()) {
            return;
        }
        try {
            emitter.send(SseEmitter.event().data(snapshot, MediaType.APPLICATION_JSON));
        } catch (Exception broken) {
            open.set(false);
        }
    }

    private static void close(AtomicBoolean open, AtomicReference<ChatEventBus.Subscription> subscription) {
        open.set(false);
        ChatEventBus.Subscription current = subscription.getAndSet(null);
        if (current != null) {
            current.close();
        }
    }

    /**
     * 失败原因写成一句人话，不带头尾的堆栈。
     *
     * <p>它会原样进 UI，堆栈里全是内部类名，对看的人没有意义；要追栈去日志。
     */
    private static String reasonOf(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }

    /**
     * 提交的回执。
     *
     * @param chatId 这一轮所属的会话
     * @param status {@code started} 已提交 / {@code running} 这个会话已有活动的一轮 /
     *     {@code rejected} 线程池满
     */
    public record SendResponse(String chatId, String status) {
    }
}
