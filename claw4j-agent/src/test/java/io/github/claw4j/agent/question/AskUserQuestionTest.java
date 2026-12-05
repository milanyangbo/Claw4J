package io.github.claw4j.agent.question;

import io.github.claw4j.domain.ContextKeys;
import io.github.claw4j.domain.port.OutboundDelivery;
import io.github.claw4j.domain.principal.Principal;
import io.github.claw4j.domain.question.QuestionGate;
import io.github.claw4j.domain.turn.TurnEvent;
import io.github.claw4j.domain.turn.TurnEventSink;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 交互提问这一层：谁答、怎么答、答不上来怎么办。
 *
 * <p>不起 Spring：{@link PendingQuestions} 只认 {@link OutboundDelivery} 与 {@link Principal}
 * 两个东西，用一张 map 记"推出去了什么"就能断言到"问题真的到了那段对话"。
 */
@DisplayName("交互提问：运行内等待，答案从对话里回来")
class AskUserQuestionTest {

    /** 一个问题、两个选项，第二个是推荐项。 */
    private static final String QUESTION = "部署到哪个环境？";

    /** 推出去的东西：会话地址 → 那段话。 */
    private final Map<String, String> pushed = new ConcurrentHashMap<>();

    private final OutboundDelivery feishu = new OutboundDelivery() {

        @Override
        public String channel() {
            return "feishu";
        }

        @Override
        public void send(String channelRef, String text) {
            pushed.put(channelRef, text);
        }
    };

    private final ExecutorService waiting = Executors.newCachedThreadPool();

    @Test
    @DisplayName("回数字 / 选项名 / 自由文本都能答对，答案按问题 id 分组")
    void plainTextAnswersResolvePendingQuestion() throws Exception {
        PendingQuestions gate = gate();
        Future<QuestionGate.Outcome> outcome = askInBackground(gate, singleChoiceAsk(Duration.ofSeconds(5)));
        awaitPushed("chat-1");

        assertThat(gate.answer("feishu", "chat-1", asker(), "2").verdict())
                .as("这句话该被当成答案消费掉")
                .isEqualTo(QuestionGate.Verdict.ACCEPTED);

        assertThat(outcome.get(3, TimeUnit.SECONDS).answers())
                .as("数字 2 要换成选项名：模型拿到的该是人在选的那个东西，不是一个序号")
                .containsEntry("deploy_target", List.of("预发"));

        assertThat(pushed.get("chat-1"))
                .as("问题要真的推到那段对话里，并且带上可选的选项")
                .contains(QUESTION)
                .contains("生产")
                .contains("预发");
    }

    @Test
    @DisplayName("答复的人与提问的人权限不一致时不当答案：那句话走正常一轮，问题等到超时")
    void answererMustMatchTheAsker() throws Exception {
        PendingQuestions gate = gate();
        Future<QuestionGate.Outcome> outcome = askInBackground(gate, singleChoiceAsk(Duration.ofMillis(400)));
        awaitPushed("chat-1");

        assertThat(gate.answer("feishu", "chat-1", other(), "1").verdict())
                .as("别人一句话就能替提问人做决定，等于绕过他手里那个选择")
                .isEqualTo(QuestionGate.Verdict.NOT_WAITING);

        assertThat(outcome.get(3, TimeUnit.SECONDS).status())
                .isEqualTo(QuestionGate.Status.NO_ANSWER);
    }

    @Test
    @DisplayName("没人答就按没答收场，登记表里不留残渣")
    void timeoutYieldsNoAnswer() throws Exception {
        PendingQuestions gate = gate();
        Future<QuestionGate.Outcome> outcome = askInBackground(gate, singleChoiceAsk(Duration.ofMillis(200)));

        assertThat(outcome.get(3, TimeUnit.SECONDS).status()).isEqualTo(QuestionGate.Status.NO_ANSWER);
        assertThat(gate.pending("feishu", "chat-1"))
                .as("超时之后还挂着的话，下一句无关的话会被当成迟到的答案")
                .isEmpty();
    }

    @Test
    @DisplayName("没有推送面的通道不等人：立刻说这儿问不了，模型改用普通文字问")
    void surfaceWithoutPushIsUnsupported() {
        PendingQuestions gate = new PendingQuestions(List.of(), Duration.ofSeconds(5), null);

        QuestionGate.Outcome outcome = gate.ask(new QuestionGate.Ask(
                "wecom", "chat-1", asker(), "run-1", singleChoice(), Duration.ofSeconds(5)));

        assertThat(outcome.status())
                .as("既没有 OutboundDelivery 又不是 http：等下去也没人看得见这个问题")
                .isEqualTo(QuestionGate.Status.UNSUPPORTED);
    }

    @Test
    @DisplayName("同一段对话只挂一个问题：第二个立刻按没答返回，不顶掉正在等的那一个")
    void onePendingPerConversation() throws Exception {
        PendingQuestions gate = gate();
        Future<QuestionGate.Outcome> first = askInBackground(gate, singleChoiceAsk(Duration.ofSeconds(5)));
        awaitPushed("chat-1");

        QuestionGate.Outcome second = gate.ask(new QuestionGate.Ask(
                "feishu", "chat-1", asker(), "run-2",
                List.of(question("还要问一句？", "是", "否")), Duration.ofSeconds(5)));

        assertThat(second.status()).isEqualTo(QuestionGate.Status.NO_ANSWER);
        assertThat(gate.answer("feishu", "chat-1", asker(), "2").consumed())
                .as("第二个问题不能把第一个挤掉：挤掉的话，先那一轮永远等不到答案")
                .isTrue();
        assertThat(first.get(3, TimeUnit.SECONDS).status()).isEqualTo(QuestionGate.Status.ANSWERED);
    }

    @Test
    @DisplayName("多题要按行答：行数对上才认，对不上立刻放开那一轮而不是耗到超时")
    void multiQuestionNeedsOneLinePerQuestion() throws Exception {
        PendingQuestions gate = gate();
        List<QuestionGate.Question> questions = List.of(
                question("deploy_env", "部署到哪个环境？", "生产", "预发"),
                question("notify", "要不要通知业务方？", "要", "不要"));

        Future<QuestionGate.Outcome> ok = askInBackground(gate, new QuestionGate.Ask(
                "feishu", "chat-1", asker(), "run-1", questions, Duration.ofSeconds(5)));
        awaitPushed("chat-1");
        assertThat(gate.answer("feishu", "chat-1", asker(), "2\n1").consumed()).isTrue();
        assertThat(ok.get(3, TimeUnit.SECONDS).answers())
                .containsEntry("deploy_env", List.of("预发"))
                .containsEntry("notify", List.of("要"));

    }

    @Test
    @DisplayName("多题拆不开：结局是 invalid 并说清差几段，不是 no_answer")
    void wrongLineCountIsInvalidNotNoAnswer() throws Exception {
        PendingQuestions gate = gate();
        List<QuestionGate.Question> questions = List.of(
                question("deploy_env", "部署到哪个环境？", "生产", "预发"),
                question("notify", "要不要通知业务方？", "要", "不要"));

        Future<QuestionGate.Outcome> bad = askInBackground(gate, new QuestionGate.Ask(
                "feishu", "chat-1", asker(), "run-3", questions, Duration.ofSeconds(5)));
        awaitPushed("chat-1");

        QuestionGate.AnswerResult result = gate.answer("feishu", "chat-1", asker(), "两个都行");

        assertThat(result.verdict())
                .as("这是\"格式不对\"，不是\"没人答\"：模型按没人答继续，会拿一个没人做过的选择往下走")
                .isEqualTo(QuestionGate.Verdict.MALFORMED);
        assertThat(result.note())
                .as("回执要说清期望几题、实收几段，只说\"格式不对\"等于让人再猜一次")
                .contains("2 个问题")
                .contains("1 段");
        assertThat(bad.get(3, TimeUnit.SECONDS).status()).isEqualTo(QuestionGate.Status.INVALID);
    }

    @Test
    @DisplayName("单题随便一句话仍然算答了：不许把\"格式不对\"变成过拒")
    void singleQuestionAnyTextIsStillAnswered() throws Exception {
        PendingQuestions gate = gate();
        Future<QuestionGate.Outcome> outcome = askInBackground(gate, singleChoiceAsk(Duration.ofSeconds(5)));
        awaitPushed("chat-1");

        assertThat(gate.answer("feishu", "chat-1", asker(), "你看着办").verdict())
                .as("单题没有\"行数对不上\"这回事")
                .isEqualTo(QuestionGate.Verdict.ACCEPTED);
        assertThat(outcome.get(3, TimeUnit.SECONDS).answers())
                .containsEntry("deploy_target", List.of("你看着办"));
    }

    @Test
    @DisplayName("格式不对这件事要传到模型那里：工具结果是 invalid，不是 no_answer")
    void invalidOutcomeReachesTheModelAsInvalid() {
        String note = "这轮有 4 个问题，答复只拆出 3 段。请按顺序分行回答，一题一行。";
        QuestionGate refusing = new QuestionGate() {

            @Override
            public Outcome ask(Ask ask) {
                return Outcome.invalid(note);
            }

            @Override
            public AnswerResult answer(String channel, String chatRef, Principal who, String text) {
                return AnswerResult.notWaiting();
            }
        };
        ToolContext context = new ToolContext(Map.of(
                ContextKeys.PRINCIPAL, asker(),
                ContextKeys.CHAT_REF, "chat-1",
                ContextKeys.CHANNEL, "feishu"));

        String result = new AskUserTool(refusing).askUserQuestion(List.of(
                new AskUserTool.Question("scope", "跑哪个月", "统计哪个月？", List.of(), false)), context);

        assertThat(result)
                .as("说成 no_answer 的话，模型会以为人什么都没说，于是自己拍板")
                .contains("\"status\":\"invalid\"")
                .contains("4 个问题")
                .doesNotContain("no_answer");
    }

    @Test
    @DisplayName("两题原文一模一样、id 不同：答案各归各的，不会串")
    void answersAreKeyedByIdNotByQuestionText() throws Exception {
        PendingQuestions gate = gate();
        List<QuestionGate.Question> questions = List.of(
                question("east", "哪个区？", "华东", "华南", "华北"),
                question("south", "哪个区？", "华东", "华南", "华北"));

        Future<QuestionGate.Outcome> outcome = askInBackground(gate, new QuestionGate.Ask(
                "feishu", "chat-1", asker(), "run-1", questions, Duration.ofSeconds(5)));
        awaitPushed("chat-1");
        assertThat(gate.answer("feishu", "chat-1", asker(), "1\n2").consumed()).isTrue();

        assertThat(outcome.get(3, TimeUnit.SECONDS).answers())
                .as("按题目原文当键的话，两题会写进同一个格子——后一个覆盖前一个，模型拿到两个一样的答案")
                .containsEntry("east", List.of("华东"))
                .containsEntry("south", List.of("华南"));
    }

    @Test
    @DisplayName("模型给错形状时改好而不是抛异常：缺 id 补 q1、header 截 12 字、label 截 64 字")
    void malformedShapeIsRepairedNotThrown() {
        List<QuestionGate.Ask> seen = new ArrayList<>();
        QuestionGate capturing = new QuestionGate() {

            @Override
            public Outcome ask(Ask ask) {
                seen.add(ask);
                return Outcome.noAnswer();
            }

            @Override
            public AnswerResult answer(String channel, String chatRef, Principal who, String text) {
                return AnswerResult.notWaiting();
            }
        };
        ToolContext context = new ToolContext(Map.of(
                ContextKeys.PRINCIPAL, asker(),
                ContextKeys.CHAT_REF, "chat-1",
                ContextKeys.CHANNEL, "feishu"));

        String result = new AskUserTool(capturing).askUserQuestion(List.of(
                new AskUserTool.Question(null, "部署目标环境这个标签特别长", "部署到哪？",
                        List.of(new AskUserTool.Option("x".repeat(80), null)), false)), context);

        assertThat(result).as("工具不该抛异常：一抛这一轮就断了").contains("no_answer");
        QuestionGate.Question asked = seen.getFirst().questions().getFirst();
        assertThat(asked.id()).as("缺 id 就补一个，不然答案没地方放").isEqualTo("q1");
        assertThat(asked.header()).as("芯片位放不下长标签").hasSize(12);
        assertThat(asked.options().getFirst().label()).hasSize(64);
    }

    @Test
    @DisplayName("子 Agent 的工具面里没有提问工具：问不出来就别摆在眼前")
    void subagentsDoNotGetTheAskTool() {
        ToolCallback ask = MethodToolCallbackProvider.builder()
                .toolObjects(new AskUserTool(QuestionGate.unsupported()))
                .build()
                .getToolCallbacks()[0];
        ToolCallback other = MethodToolCallbackProvider.builder()
                .toolObjects(new DemoTools())
                .build()
                .getToolCallbacks()[0];

        assertThat(AskUserTool.mainSessionOnly(List.of(ask, other)))
                .as("提问会把这一轮停下来等人，而没人盯着子 Agent 那个会话等一句答案")
                .extracting(callback -> callback.getToolDefinition().name())
                .containsExactly("demo_echo");
    }

    @Test
    @DisplayName("描述里有 OpenClaw 那几条反向约束：不许拿它问能否继续、不许在正文里列选项代替它")
    void descriptionCarriesTheTwoWayContract() {
        String description = MethodToolCallbackProvider.builder()
                .toolObjects(new AskUserTool(QuestionGate.unsupported()))
                .build()
                .getToolCallbacks()[0].getToolDefinition().description();

        assertThat(description)
                .as("只说\"何时该用\"的话，模型会在正文里写两个选项了事——这正是 B7 一直红的原因")
                .contains("Do not list the options as plain text in your reply")
                .contains("Do not use it to ask whether you may continue")
                .contains("(Recommended)");
    }

    @Test
    @DisplayName("问人的那一刻往会话事件流发一条：页面靠它知道有题了，不用定时来问")
    void questionIsAnnouncedOnTheSessionEventStream() {
        List<TurnEvent> events = new ArrayList<>();
        TurnEventSink sink = (chatId, type, text, executionId) ->
                events.add(new TurnEvent(chatId, events.size(), type, text, executionId, Instant.now()));
        QuestionGate answering = new QuestionGate() {

            @Override
            public Outcome ask(Ask ask) {
                return Outcome.noAnswer();
            }

            @Override
            public AnswerResult answer(String channel, String chatRef, Principal who, String text) {
                return AnswerResult.notWaiting();
            }
        };
        ToolContext context = new ToolContext(Map.of(
                ContextKeys.PRINCIPAL, asker(),
                ContextKeys.CHAT_REF, "http:chat-1",
                ContextKeys.CHANNEL, "http",
                ContextKeys.EXECUTION_ID, "run-1"));

        new AskUserTool(answering, sink).askUserQuestion(List.of(
                new AskUserTool.Question("scope", "跑哪个月", "统计哪个月？", List.of(), false)), context);

        assertThat(events)
                .as("没有这一条，页面只能每 2 秒去问一次 /api/chat/questions（空闲也在问）")
                .hasSize(1);
        assertThat(events.getFirst().type()).isEqualTo(TurnEvent.QUESTION_PENDING);
        assertThat(events.getFirst().chatId()).as("会话键要与 ChatEventBus 用的是同一个")
                .isEqualTo("http:chat-1");
        assertThat(events.getFirst().text()).isEqualTo("1 个问题 · 等你答");
    }

    @Test
    @DisplayName("没装事件流时提问照旧：headless 与定时任务不该因为没人看就失败")
    void askingWorksWithoutAnEventSink() {
        QuestionGate refusing = new QuestionGate() {

            @Override
            public Outcome ask(Ask ask) {
                return Outcome.noAnswer();
            }

            @Override
            public AnswerResult answer(String channel, String chatRef, Principal who, String text) {
                return AnswerResult.notWaiting();
            }
        };
        ToolContext context = new ToolContext(Map.of(
                ContextKeys.PRINCIPAL, asker(),
                ContextKeys.CHAT_REF, "http:chat-1",
                ContextKeys.CHANNEL, "http"));

        String result = new AskUserTool(refusing).askUserQuestion(List.of(
                new AskUserTool.Question("scope", "跑哪个月", "统计哪个月？", List.of(), false)), context);

        assertThat(result).contains("no_answer");
    }

    private static QuestionGate.Question question(String id, String text, String... labels) {
        List<QuestionGate.Option> options = Arrays.stream(labels)
                .map(label -> new QuestionGate.Option(label, null))
                .toList();
        return new QuestionGate.Question(id, "部署", text, options, false);
    }

    private static List<QuestionGate.Question> singleChoice() {
        return List.of(question("deploy_target", QUESTION, "生产", "预发"));
    }

    private static QuestionGate.Ask singleChoiceAsk(Duration timeout) {
        return new QuestionGate.Ask("feishu", "chat-1", asker(), "run-1", singleChoice(), timeout);
    }

    private Future<QuestionGate.Outcome> askInBackground(PendingQuestions gate, QuestionGate.Ask ask) {
        return waiting.submit(() -> gate.ask(ask));
    }

    private PendingQuestions gate() {
        return new PendingQuestions(List.of(feishu), Duration.ofSeconds(5), null);
    }

    /** 等问题真的推出去，再答：那一轮在线程池里，抢跑会拿到空的登记表。 */
    private void awaitPushed(String chatRef) throws InterruptedException {
        for (int i = 0; i < 100 && !pushed.containsKey(chatRef); i++) {
            Thread.sleep(10);
        }
        assertThat(pushed).as("问题一直没有推到 %s", chatRef).containsKey(chatRef);
    }

    private static Principal asker() {
        return new Principal("u1");
    }

    private static Principal other() {
        return new Principal("u2");
    }

    /** 一个与提问无关的工具：用来验"剔掉提问工具"只剔它自己。 */
    static final class DemoTools {

        @Tool(name = "demo_echo", description = "Echo the text back.")
        public String echo(@ToolParam(description = "Text to echo") String text) {
            return text;
        }
    }
}
