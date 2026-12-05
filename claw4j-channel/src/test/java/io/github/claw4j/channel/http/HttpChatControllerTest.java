package io.github.claw4j.channel.http;

import io.github.claw4j.channel.http.HttpChatController.AskRequest;
import io.github.claw4j.channel.http.HttpChatController.ErrorResponse;
import io.github.claw4j.channel.http.HttpChatController.InvalidRequestException;
import io.github.claw4j.channel.spi.PrincipalRejectedException;
import io.github.claw4j.channel.spi.TooBusyException;
import io.github.claw4j.domain.NotifyPolicy;
import io.github.claw4j.domain.port.AgentPort;
import io.github.claw4j.domain.port.InboundMessage;
import io.github.claw4j.domain.port.OutboundMessage;
import io.github.claw4j.domain.question.QuestionGate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.function.Consumer;

import java.lang.reflect.RecordComponent;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 控制器的对外形状：SSE 的两个事件发得出去，三个错误各回各的码。
 *
 * <p>不并进 {@code HttpChatChannelTest}，因为那边测的是消息怎么交给 AgentPort，这一份测的是
 * 交给浏览器的是什么。两者错法不同：前者错是拿错身份，后者错是客户端收到 500、
 * 或者 SSE 流永远不结束，而服务端日志干干净净。
 *
 * <p>这里不断言 SSE 的分帧文本（那要起 servlet 容器），只断言块真的被推给了 emitter、
 * 以及错误处理返回哪个状态码，这两件事是控制器自己的责任。
 */
class HttpChatControllerTest {

    private static final String CHAT_ID = "http:u-1";

    @Test
    @DisplayName("流式：普通块与结束块都推到 emitter 上，代理跑完后收尾不抛")
    void streamPushesChunksAndCompletes() {
        ScriptedAgent agent = new ScriptedAgent(
                OutboundMessage.chunk(CHAT_ID, "第一段"),
                OutboundMessage.of(CHAT_ID, ""));

        var emitter = controller(agent, Runnable::run)
                .stream(new AskRequest("上周成交额"), "u-1", null);

        assertNotNull(emitter, "流式必须当场把 emitter 交回容器，不能在请求线程上等模型");
        assertEquals(1, agent.received.size());
        assertEquals(2, agent.pushed.size(), "两块（正文 + 结束）都该被推到 emitter 上");
    }

    @Test
    @DisplayName("流式：Agent 失败时收尾的是连接，不是把异常抛回请求线程")
    void streamFailureEndsTheConnection() {
        ScriptedAgent agent = new ScriptedAgent();
        agent.failingWith(new IllegalStateException("模型连不上"));

        // 不抛就是这条的全部要求：抛出去会让客户端等到超时，而日志里只有一行堆栈
        assertNotNull(controller(agent, Runnable::run)
                .stream(new AskRequest("问题"), "u-1", null));
    }

    @Test
    @DisplayName("认人失败回 401：不暴露系统里登记了哪些角色")
    void principalRejectionMapsTo401() {
        ResponseEntity<ErrorResponse> response = controller(new ScriptedAgent(), Runnable::run)
                .onPrincipalRejected(new PrincipalRejectedException("没有这个角色"));

        assertEquals(HttpStatus.UNAUTHORIZED, response.getStatusCode());
        assertEquals("没有这个角色", response.getBody().error());
    }

    @Test
    @DisplayName("请求本身有问题回 400：这是调用方写错了，不是服务坏了")
    void invalidRequestMapsTo400() {
        ResponseEntity<ErrorResponse> response = controller(new ScriptedAgent(), Runnable::run)
                .onInvalidRequest(new InvalidRequestException("text 不能为空"));

        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertEquals("text 不能为空", response.getBody().error());
    }

    @Test
    @DisplayName("线程池满回 503：过载要让调用方知道可以重试，不能混成 400")
    void overloadMapsTo503() {
        ResponseEntity<ErrorResponse> response = controller(new ScriptedAgent(), Runnable::run)
                .onTooBusy(new TooBusyException());

        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, response.getStatusCode());
        assertNotNull(response.getBody().error());
    }

    @Test
    @DisplayName("没有可回答的内容：同步与流式都在进 Agent 之前拒掉，不占线程池")
    void blankTextIsRejectedBeforeReachingTheAgent() {
        ScriptedAgent agent = new ScriptedAgent();
        HttpChatController controller = controller(agent, Runnable::run);

        assertThrows(InvalidRequestException.class,
                () -> controller.ask(new AskRequest("   "), "u-1", null));
        assertThrows(InvalidRequestException.class,
                () -> controller.stream(new AskRequest(""), "u-1", null));

        assertEquals(0, agent.received.size());
    }

    /**
     * 请求体里没有 {@code executionId}（ADR-0027）。
     *
     * <p>留着它，它会静默变成一个没人读的摆设，下一个看接口文档的人会以为带上它就能接着做，
     * 而那条路要求一件事能跨请求活着。这条用反射钉住参数名：把 executionId 加回去的那一刻它就红。
     */
    @Test
    @DisplayName("/api/chat 的请求体只有 text 与 notifyPolicy：没有续跑令牌")
    void theRequestCarriesNoResumeToken() {
        assertEquals(List.of("text", "notifyPolicy"),
                Arrays.stream(AskRequest.class.getRecordComponents())
                        .map(RecordComponent::getName).toList(),
                "加回 executionId 就等于把「一件事能跨请求活着」重新引进来，而它正是这一版要拆掉的");
    }

    @Test
    @DisplayName("通道名与通知策略随消息下去：结果以后能不能被找回、要不要吵人，都靠这两个字段")
    void channelAndNotifyPolicyReachTheAgent() {
        ScriptedAgent agent = new ScriptedAgent();
        HttpChatController controller = controller(agent, Runnable::run);

        controller.ask(new AskRequest("继续", " silent "), "u-1", null);
        controller.ask(new AskRequest("随口问问"), "u-1", null);

        InboundMessage silent = agent.received.getFirst();
        assertEquals(HttpChatController.CHANNEL, silent.channel(),
                "没有通道名，这件事做完之后没人能把它送回原处");
        assertEquals(NotifyPolicy.SILENT, silent.notifyPolicy(),
                "前后空白不该让一句写对的请求落到 400");
        assertEquals(NotifyPolicy.DONE_ONLY, agent.received.getLast().notifyPolicy(),
                "不点名就该是交互式的默认档：做完了说一次");
    }

    @Test
    @DisplayName("notifyPolicy 拼错就 400：静默退回默认的方向是「该说的一次没说」")
    void unknownNotifyPolicyIsRejected() {
        ScriptedAgent agent = new ScriptedAgent();

        assertThrows(InvalidRequestException.class, () -> controller(agent, Runnable::run)
                .ask(new AskRequest("问题", "slience"), "u-1", null));

        assertEquals(0, agent.received.size(), "拼错的请求不该先跑一遍再报错");
    }

    /**
     * 客户端离开不等于这一轮该停（ADR-0072）。
     *
     * <p>这条判的是"钱有没有白花"：原来 {@code onCompletion} 与 {@code onError} 也 {@code cancel(true)}，
     * 用户切个页面就把正在跑的模型调用打断，token 已经计费、结论一个字没留。
     *
     * <p>为什么用子类接回调：{@code emitter.complete()} 在单测里**不会**触发 {@code onCompletion}
     * ——那是 MVC 容器在连接收尾时做的。直接调 complete 只有"看起来测了"，把 cancel 加回去照样绿。
     * 这里把三条回调截下来自己按真实顺序跑一遍：连接结束 → 任务必须还活着；超时到点 → 必须取消。
     */
    @Test
    @DisplayName("客户端离开不中断任务，只有超时该杀它（ADR-0072）")
    void leavingDoesNotCancelTheTurn() {
        CompletableFuture<Void> agent = new CompletableFuture<>();
        RecordingEmitter emitter = new RecordingEmitter();

        HttpChatController.bindLifecycle(emitter, agent);

        // 容器在连接收尾时依次跑这两个：客户端正常关页面走 completion，断网走 error。
        if (emitter.completion != null) {
            emitter.completion.run();
        }
        if (emitter.error != null) {
            emitter.error.accept(new java.io.IOException("客户端断开"));
        }
        assertFalse(agent.isCancelled(), "连接走了不该把这一轮带走：结论还没落进会话");

        assertNotNull(emitter.timeout, "超时这一路不再取消任务，等于卡住的调用可以一直烧钱");
        emitter.timeout.run();
        assertTrue(agent.isCancelled(), "超时到了还没取消，那条止损就没了");
    }

    @Test
    @DisplayName("答复拆不开回 422 并写清差在哪：回 204 的话调用方会以为答上了")
    void malformedAnswerIs422WithReason() {
        String note = "这轮有 4 个问题，答复只拆出 3 段。请按顺序分行回答，一题一行。";
        HttpChatController controller = controller(new ScriptedAgent(), Runnable::run,
                answering(QuestionGate.AnswerResult.malformed(note)));

        ResponseEntity<?> response = controller.answer(
                new HttpChatController.AnswerRequest("上一个自然月\n每月 1 日 09:00\n推一条给我"),
                "u-1", "chat-1");

        assertEquals(HttpStatus.UNPROCESSABLE_ENTITY, response.getStatusCode(),
                "拆不开不是\"收下了\"：204 让调用方以为这句被当成答案用了");
        assertNotNull(response.getBody(), "没有正文，调用方不知道差在哪");
        assertTrue(response.getBody() instanceof ProblemDetail, "语义错误按 RFC 9457 回，不另造形状");
        assertEquals(note, ((ProblemDetail) response.getBody()).getDetail());
    }

    @Test
    @DisplayName("没人在等时仍是 409：不许把\"格式不对\"的 422 用在\"没人等\"上")
    void answerWithoutPendingQuestionIs409() {
        HttpChatController controller = controller(new ScriptedAgent(), Runnable::run,
                answering(QuestionGate.AnswerResult.notWaiting()));

        ResponseEntity<?> response = controller.answer(
                new HttpChatController.AnswerRequest("随便说一句"), "u-1", "chat-1");

        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
    }

    /** 把三条回调截下来，好在测试里按容器的方式触发它们。 */
    private static final class RecordingEmitter extends SseEmitter {

        private Runnable completion;

        private Runnable timeout;

        private Consumer<Throwable> error;

        @Override
        public void onCompletion(Runnable callback) {
            this.completion = callback;
            super.onCompletion(callback);
        }

        @Override
        public void onTimeout(Runnable callback) {
            this.timeout = callback;
            super.onTimeout(callback);
        }

        @Override
        public void onError(Consumer<Throwable> callback) {
            this.error = callback;
            super.onError(callback);
        }
    }

    // ---------------------------------------------------------------- 装配

    private static HttpChatController controller(AgentPort agent, Executor executor) {
        HttpChannelProperties properties = new HttpChannelProperties();
        properties.setUsers(java.util.Set.of("u-1"));
        return new HttpChatController(
                new HttpChatChannel(agent, executor),
                new HttpPrincipalResolver(properties),
                properties,
                null);
    }

    /**
     * 带提问闸门的控制器。
     *
     * <p>{@code ObjectProvider} 用真的（不是手写的桩）：控制器对它的调用就 {@code getIfAvailable()}
     * 一个，而"注入的是不是同一个实例"正是 {@code /answer} 那条路要验的。
     *
     * @param agent 假 Agent
     * @param executor 执行器
     * @param gate 提问闸门
     * @return 控制器
     */
    private static HttpChatController controller(AgentPort agent, Executor executor, QuestionGate gate) {
        HttpChannelProperties properties = new HttpChannelProperties();
        properties.setUsers(java.util.Set.of("u-1"));
        DefaultListableBeanFactory factory = new DefaultListableBeanFactory();
        factory.registerSingleton("questions", gate);
        return new HttpChatController(
                new HttpChatChannel(agent, executor),
                new HttpPrincipalResolver(properties),
                properties,
                factory.getBeanProvider(QuestionGate.class));
    }

    /**
     * 结局由用例指定的闸门：这几条测的是传输（状态码与正文），不是登记表的解析规则。
     *
     * @param result 这一句的结局
     * @return 闸门
     */
    private static QuestionGate answering(QuestionGate.AnswerResult result) {
        return new QuestionGate() {

            @Override
            public QuestionGate.Outcome ask(QuestionGate.Ask ask) {
                return QuestionGate.Outcome.noAnswer();
            }

            @Override
            public QuestionGate.AnswerResult answer(String channel, String chatRef,
                                                     io.github.claw4j.domain.principal.Principal who,
                                                     String text) {
                return result;
            }
        };
    }

    /** 按脚本回块，并记录"推给调用方的回调一共被调了几次"。 */
    private static final class ScriptedAgent implements AgentPort {

        private final List<InboundMessage> received = new CopyOnWriteArrayList<>();

        private final List<OutboundMessage> pushed = new CopyOnWriteArrayList<>();

        private final List<OutboundMessage> script;

        private RuntimeException failure;

        ScriptedAgent(OutboundMessage... script) {
            this.script = List.of(script);
        }

        void failingWith(RuntimeException failure) {
            this.failure = failure;
        }

        @Override
        public OutboundMessage reply(InboundMessage message) {
            received.add(message);
            if (failure != null) {
                throw failure;
            }
            return OutboundMessage.of(message.chatId(), "答复");
        }

        @Override
        public void stream(InboundMessage message, Consumer<OutboundMessage> onChunk) {
            received.add(message);
            if (failure != null) {
                throw failure;
            }
            for (OutboundMessage chunk : script) {
                pushed.add(chunk);
                onChunk.accept(chunk);
            }
        }
    }
}
