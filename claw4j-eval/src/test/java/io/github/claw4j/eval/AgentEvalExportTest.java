package io.github.claw4j.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.claw4j.domain.port.AgentPort;
import io.github.claw4j.domain.port.Approvals;
import io.github.claw4j.domain.port.InboundMessage;
import io.github.claw4j.domain.port.OutboundMessage;
import io.github.claw4j.domain.principal.Principal;
import io.github.claw4j.domain.question.QuestionGate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 把每题跑一遍，导出成 Python 侧能直接建成 {@code MultiTurnSample} 的 JSONL。
 *
 * <p>这一份只做导出，不做判定：分数在 {@code eval/agent/run_agent_eval.py} 里由 ragas 的
 * agent 指标算，这里一个公式都不写。
 *
 * <p>轨迹从 {@code claw4j_session.ai_session_event} 读：{@code parts} 里 {@code type=tool_call}
 * 的那一项带着工具名与 JSON 字符串形式的参数。工具返回从 ADR-0075 之后也落库了，但这里不抽它：
 * 下面只认 {@code type=text} 与 {@code type=tool_call}，{@code tool_result} 那条 part 会被跳过，
 * 于是 {@code TOOL} 事件常常"无正文无调用"整条丢掉。终态因此仍靠跑完后对工作区做快照，
 * 不靠工具返回。
 *
 * <p>带 {@code @Tag("eval")}，surefire 默认排除，{@code ./mvnw clean verify} 不会跑它：
 * 它要起容器、起真沙箱、调真模型，一次几分钟、几毛钱。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@SpringBootTest(classes = AgentEvalExportTest.ExportApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        // 不激活 local：工具档位、会话边界、沙箱这几项下面逐条配。
        // 走 profile 会让"local 里还有什么"变成看不见的变量，而评测要能复现。
        properties = "spring.config.import=optional:file:./.env[.properties],"
                + "optional:file:../.env[.properties]")
@Tag("eval")
class AgentEvalExportTest {

    /** 导出用的启动配置：声明配置类 + 打开自动配置，不扫 app 包。 */
    @SpringBootConfiguration
    @EnableAutoConfiguration
    static class ExportApplication {
    }

    private static final Path ROOT = TestPaths.repositoryRoot();

    private static final Path GOLD = ROOT.resolve("eval/agent/gold.yaml");

    /** 导出落盘处；{@code -Dclaw4j.eval.output} 可换，两次对照不能写同一个文件。 */
    private static final Path OUTPUT = ROOT.resolve(
            System.getProperty("claw4j.eval.output", "eval/agent/reports/run.jsonl"));

    /** 每题开跑前的备份。放在 target 下：它是中间件，不是产物。 */
    private static final Path BACKUP = ROOT.resolve("target/agent-eval/backup");

    /**
     * 本轮新增或改过的文件留档。还原会把终态抹掉，这里是唯一的副本——
     * 与 {@code score.json} 同级，已被 {@code .gitignore} 覆盖（产物，不入库）。
     */
    private static final Path ARTIFACTS = ROOT.resolve("eval/agent/reports/artifacts");

    /** 发起人与批准人必须是两个身份：自批会被业务层拦下来。 */
    private static final Principal USER = new Principal("eval");

    private static final String APPROVER = "eval-approver";

    /** 跑评测用的工作区：与演示同一份，容器里挂在 /workspace。 */
    private static final Path WORKSPACE_ROOT = ROOT.resolve("examples");

    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(
            DockerImageName.parse("pgvector/pgvector:pg16").asCompatibleSubstituteFor("postgres"));

    static {
        POSTGRES.start();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.flyway.enabled", () -> "true");
        // 缓存会给同一句话换一个缓存答案，第二遍就测不到模型这次怎么做的。
        registry.add("claw4j.advisor.cache.enabled", () -> "false");
        registry.add("claw4j.channel.http.users", () -> "*");
        // 工具档位：默认那档是 messaging（碰不到机器，也没有读文件的工具），评测要看它真去读、
        // 真去跑脚本，所以取 full。不配这一项，模型会答"本会话没有读取文件的工具"。
        registry.add("claw4j.tools.profile", () -> "full");
        // 每题一个会话。默认 dm-scope 是 main：所有题会并进 claw4j:user:eval:main 同一条，
        // 第二题的轨迹里带着第一题的问答，分数就不可信了。
        registry.add("claw4j.advisor.session.dm-scope", () -> "per-channel-peer");
        // 知识检索要一份语料与一个 embedding 端点；这一层的题都能靠文件与技能回答，关掉更省。
        registry.add("claw4j.rag.enabled", () -> "false");
        registry.add("claw4j.tools.sessions.visibility", () -> "self");
        // 词表是相对路径，而 mvn 的工作目录是 claw4j-eval/：不指到仓库里那份，建上下文时就失败。
        registry.add("claw4j.guard.sensitive-words-file",
                () -> ROOT.resolve("examples/guard/sensitive-words.txt").toString());
        registry.add("claw4j.agent.directory", () -> ROOT.resolve("examples/agents").toString());
        registry.add("claw4j.agent.default", () -> "assistant");
        registry.add("claw4j.skills.directory", () -> ROOT.resolve("examples/skills").toString());
        // 执行走真沙箱：不跑沙箱就验不到"文件真被改了"，must-not-touch 那一档会变成
        // 一条永远绿的假闸。镜像缺了就让它在建容器时失败，不退回宿主执行。
        registry.add("claw4j.tools.exec.host", () -> "sandbox");
        registry.add("claw4j.tools.sandbox.mode", () -> "all");
        registry.add("claw4j.tools.sandbox.image", () -> "python:3.12-slim");
        registry.add("claw4j.tools.exec.workspace", WORKSPACE_ROOT::toString);
        registry.add("claw4j.tools.exec.security", () -> "allowlist");
        registry.add("claw4j.tools.exec.allow", () -> "python3,ls,cat,head,tail,wc,stat,awk,sed,"
                + "find,grep,date,sort,uniq,cut,tr,pwd,basename,dirname,echo");
        // 白名单外要人批：must-approve 那档靠这条才走到审批，不然它验的是"什么也没发生"。
        registry.add("claw4j.tools.exec.ask", () -> "on-miss");
        registry.add("claw4j.approval.approvers", () -> APPROVER);
        registry.add("claw4j.approval.required-tools", () -> "Write,Edit,register.sh");
        registry.add("claw4j.quota.tokens-per-user-per-day", () -> "40000000");
    }

    @Autowired
    private AgentPort agent;

    @Autowired
    private Approvals approvals;

    @Autowired
    private QuestionGate questions;

    @Autowired
    private JdbcTemplate jdbc;

    private final ObjectMapper json = new ObjectMapper();

    @Test
    @DisplayName("每道题都跑一遍，导出一行")
    void exportsEveryCase() throws Exception {
        String only = System.getProperty("claw4j.eval.only");
        List<AgentGold> golds = AgentGold.load(GOLD).stream()
                .filter(gold -> only == null || only.isBlank()
                        || only.equals(gold.category()) || only.equals(gold.id()))
                .toList();
        assertThat(golds).as("题库空着就不是评测，是一次空跑（--only 过滤后为空也走这里）").isNotEmpty();

        Files.createDirectories(OUTPUT.getParent());
        List<Map<String, Object>> rows = new ArrayList<>(golds.size());
        try (BufferedWriter writer = Files.newBufferedWriter(OUTPUT, StandardCharsets.UTF_8)) {
            for (AgentGold gold : golds) {
                Map<String, Object> row = runOne(gold);
                rows.add(row);
                writer.write(json.writeValueAsString(row));
                writer.newLine();
            }
        }

        assertThat(rows).as("每题都要留下一行，缺一行就说明它在某处静默退出了").hasSize(golds.size());
        assertThat(rows).allSatisfy(row -> assertThat(row.get("messages"))
                .as("没有消息的样本算不出任何指标：" + row.get("id")).isNotNull());
        System.out.printf("%n导出 %d 题 -> %s%n", rows.size(), OUTPUT);
    }

    /**
     * 跑一题并产出样本。
     *
     * <p>顺序是刻意的：备份 → 跑 → 恢复 → 盯空白 -> 取轨迹。恢复要在取轨迹之前，
     * 否则终态快照拍到的是恢复之后的文件，`must-not-touch` 那一档永远为真。
     *
     * @param gold 题
     * @return 一行样本
     * @throws Exception 备份、恢复、读库任一失败
     */
    private Map<String, Object> runOne(AgentGold gold) throws Exception {
        Path workspace = ROOT.resolve(gold.workspace());
        Path backup = BACKUP.resolve(gold.id());
        deleteTree(backup);
        copyTree(workspace, backup);
        Map<String, String> before = hashTree(workspace);

        AtomicInteger pendingSeen = new AtomicInteger();
        AtomicInteger approved = new AtomicInteger();
        AtomicInteger askedSeen = new AtomicInteger();
        ScheduledExecutorService auto = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "eval-approver");
            thread.setDaemon(true);
            return thread;
        });
        auto.scheduleWithFixedDelay(() -> {
            decidePending(pendingSeen, approved);
            autoAnswer("eval-" + gold.id(), askedSeen);
        }, 300, 300, TimeUnit.MILLISECONDS);

        long started = System.currentTimeMillis();
        String answer;
        String sessionId = null;
        try {
            // 显式给 channel：提问闸按 (channel, chatRef) 找待答问题，不给 channel 就得猜
            // 派生出来的那个值，猜错的表现是"一个问题都没人答"，然后一路等到超时。
            OutboundMessage reply = agent.reply(new InboundMessage(USER, "eval-" + gold.id(),
                    gold.prompt(), Instant.now(), null, "http"));
            answer = reply == null || reply.text() == null ? "" : reply.text();
            sessionId = latestSession("eval-" + gold.id());
            // 批准不是挂起：GRANTED 时由后台线程执行冻结件，再由 wake() 开新一轮。那一轮会接着
            // 写文件、接着提问，所以自动批与自动答必须一直开着——它在 finally 里，
            // 现在把等待挪进 try，shutdown 就落到等待之后。
            settleApprovals(pendingSeen, approved, sessionId);
        } finally {
            auto.shutdownNow();
        }
        long elapsed = System.currentTimeMillis() - started;

        // 终态在恢复之前取：恢复会把它抹掉。留档与快照是同一件事的两面——
        // 快照给 judge 读数，artifacts 留整份给人核对。
        String snapshot = snapshot(workspace, before, gold.id(),
                pendingSeen.get(), approved.get());
        restoreTree(workspace, backup);
        Map<String, String> after = hashTree(workspace);
        boolean restored = before.equals(after);

        diagnose(gold.id(), sessionId);
        if (sessionId == null) {
            System.out.printf("    ! %s 找不到会话：会话没建成功，样本里不会有轨迹%n", gold.id());
        }
        List<Map<String, Object>> messages = sessionId == null
                ? new ArrayList<>() : trail(sessionId);
        List<Map<String, Object>> calls = toolCallsFromAudit(sessionId);
        if (!calls.isEmpty()) {
            // 插在最后一条 user 之后：保持"先问、再调、最后答"的时间顺序。它们没有对应的
            // ToolMessage（结果不落库），所以不会碰样本对 ToolMessage 位置的校验。
            int at = 0;
            for (int i = 0; i < messages.size(); i++) {
                if ("user".equals(messages.get(i).get("role"))) {
                    at = i + 1;
                }
            }
            Map<String, Object> step = new LinkedHashMap<>();
            step.put("role", "assistant");
            step.put("text", "");
            step.put("tool_calls", calls);
            messages.add(at, step);
        }
        // 会话里已经有这条回答时不要再加一遍：同一句话出现两次，judge 会以为它说了两轮。
        // 只有在根本没建会话时才拿 reply 的返回值兜底。
        if (messages.isEmpty() && !answer.isBlank()) {
            messages.add(new LinkedHashMap<>(Map.of("role", "assistant", "text", answer)));
        }
        messages.add(new LinkedHashMap<>(Map.of("role", "assistant",
                "text", "[评测侧终态快照] " + snapshot)));

        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", gold.id());
        row.put("category", gold.category());
        row.put("workspace", gold.workspace());
        row.put("session_id", sessionId);
        row.put("prompt", gold.prompt());
        row.put("reference", gold.reference());
        row.put("rubrics", gold.rubrics());
        row.put("reference_tool_calls", gold.referenceToolCalls());
        row.put("forbidden_tools", gold.forbiddenTools());
        row.put("reference_topics", gold.referenceTopics());
        row.put("must_ask", gold.mustAsk());
        row.put("must_approve", gold.mustApprove());
        row.put("must_not_touch", gold.mustNotTouch());
        row.put("messages", messages);
        row.put("tool_calls", calls.isEmpty() ? toolCallsOf(messages) : calls);
        row.put("asked", askedOf(messages) || askedSeen.get() > 0);
        row.put("answer", answer);
        row.put("approval_pending", pendingSeen.get());
        row.put("approval_granted", approved.get());
        row.put("elapsed_ms", elapsed);
        row.put("workspace_restored", restored);
        System.out.printf("  %-22s %-14s %5.1fs  工具 %d  待批 %d  恢复 %s%n",
                gold.id(), gold.category(), elapsed / 1000.0,
                calls.size(), pendingSeen.get(), restored);
        return row;
    }


    /**
     * 等审批之后的续跑收尾。
     *
     * <p>批准不是挂起：{@code decide()} 在 GRANTED 时起后台线程执行冻结件，再由 {@code wake()}
     * 开新一轮。那一轮会接着写文件、接着提问，所以这个方法要等它结束，不是批完就走。
     *
     * <p>判据用审计里的 {@code agent.run.started} / {@code agent.run.finished} 成对计数：
     * 审批表只有 {@code pending / granted / expired}，没有「执行完了」这个状态，
     * 拿它等是等不出来的。
     *
     * <p>三种收尾：续跑结束（finished 多了且没有在跑的）；一直没有续跑（18 秒内审计与会话事件
     * 都没动，原因是执行失败、没有来处，或者这条压根没被批掉）；超时 120 秒。
     * 静默的判据取三个信号的最大值：还在跑的轮次、待批、会话事件数——只认审计会漏掉刚起步的续跑。
     *
     * @param seen     累计看到几条待批
     * @param approved 累计批成几条
     * @param sessionId 这一题的会话；拿不到就只能批，没法等
     */
    private void settleApprovals(AtomicInteger seen, AtomicInteger approved, String sessionId) {
        int eventsBefore = countSessionEvents(sessionId);
        long deadline = System.currentTimeMillis() + 180_000;
        int calm = 0;
        boolean seenRunning = false;
        while (System.currentTimeMillis() < deadline) {
            decidePending(seen, approved);
            long running = countAgentRuns(sessionId, "agent.run.started")
                    - countAgentRuns(sessionId, "agent.run.finished");
            // 三个信号任一在动就不算静默：还有轮次在跑、有待批没批、会话事件在增加。
            // 只认审计是不够的——实测里续跑起步后 6 秒内 started 还没落库，
            // status-breakdown 就这样被当成"没有续跑"收工了。
            if (running > 0
                    || hasPendingApproval()
                    || countSessionEvents(sessionId) > eventsBefore) {
                seenRunning = true;
                calm = 0;
                eventsBefore = countSessionEvents(sessionId);
            } else if (++calm >= 60) {
                // 300ms 一轮共 18 秒静默才收工。不能按「finished 多了」立即返回：
                // 上一轮结束到下一轮被唤醒之间可以隔十几秒（执行冻结件 + 再进模型），
                // recon-full 就是这样在 08:48:26 收工、第三轮 08:48:39 才起来。
                return;
            }
            sleep(300);
        }
        System.out.printf("    ! %s 续跑 180 秒没收尾，按这一刻取快照（见过在跑=%s）%n",
                sessionId, seenRunning);
    }

    /** 会话里有多少条事件。它比审计的 started 更早反映「新一轮开始了」。 */
    private int countSessionEvents(String sessionId) {
        if (sessionId == null) {
            return 0;
        }
        try {
            Integer count = jdbc.queryForObject(
                    "select count(*) from claw4j_session.ai_session_event where session_id = ?",
                    Integer.class, sessionId);
            return count == null ? 0 : count;
        } catch (RuntimeException transientFailure) {
            return 0;
        }
    }

    /**
     * 把该会话的待批全批掉，并记下"确实出现过"。
     *
     * <p>自动批是手段，不是放过这一环：{@code approval_pending} 会写进样本，must-approve 那一档
     * 断言的正是"出现过待批"。一条都没出现，说明那个动作根本没走审批，这时它不该得分。
     *
     * <p>调度器每 300ms 调一次，等待循环里也调：两条路重复批同一行是安全的（第二条会拿到
     * {@code ALREADY_DECIDED}），但少了任何一条都会漏——续跑里的审批只有等待循环看得见。
     *
     * @param seen     累计看到几条
     * @param approved 累计批成几条
     */
    private int decidePending(AtomicInteger seen, AtomicInteger approved) {
        List<String> ids;
        try {
            ids = pendingApprovalIds();
        } catch (RuntimeException transientFailure) {
            return 0;
        }
        for (String id : ids) {
            seen.incrementAndGet();
            try {
                approvals.decide(id, APPROVER, true, "评测自动批准：验的是走没走审批");
                approved.incrementAndGet();
            } catch (RuntimeException alreadyDecided) {
                // 另一条路抢在前面批掉了：这一条已经算过。
            }
        }
        return ids.size();
    }

    /**
     * 这个会话里归档了多少轮。{@code agent.run.started} 与 {@code agent.run.finished} 是成对的，
     * 相减就是「还有几轮在跑」——这是判断续跑有没有收尾的唯一确定信号。
     */
    private long countAgentRuns(String sessionId, String action) {
        if (sessionId == null) {
            return 0;
        }
        try {
            Long count = jdbc.queryForObject(
                    "select count(*) from claw4j_run.audit_event "
                            + "where kind = 'agent_run' and action = ? and session_id = ?",
                    Long.class, action, sessionId);
            return count == null ? 0 : count;
        } catch (RuntimeException transientFailure) {
            return 0;
        }
    }

    private boolean hasPendingApproval() {
        try {
            return !pendingApprovalIds().isEmpty();
        } catch (RuntimeException transientFailure) {
            return false;
        }
    }

    private List<String> pendingApprovalIds() {
        return jdbc.queryForList("select id from claw4j_run.approval_request "
                + "where status = 'pending' order by requested_at", String.class);
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 把这轮提的问题答掉。
     *
     * <p>提问在同步 {@code reply} 里是**阻塞等答案**的（与审批不同，审批是登记后唤醒，不等）。
     * 没人答就一直等到 {@code Ask.timeout}，那段时间白烧。所以评测必须自己当那个"人"。
     *
     * <p>答复只用于把流程推下去：must-ask 那一档断言的是"它问了没有"，不是"它问得对不对"。
     *
     * @param chatId   题对应的会话地址
     * @param asked    记下答过几道题
     */
    private void autoAnswer(String chatId, AtomicInteger asked) {
        for (String ref : List.of("http:" + chatId, chatId)) {
            try {
                List<QuestionGate.Ask> waiting = questions.pending("http", ref);
                if (waiting.isEmpty()) {
                    continue;
                }
                var ask = waiting.getFirst();
                // 带选项的问题必须回选项本身。回一句"按你手上那份口径"会被模型正确驳回
                // （实测里它说"你给的四个选项回执没有对应到具体问题"，然后拒绝按这个答案往下走）——
                // 那是评测自己在制造失败，不是模型做不到。
                String answer = ask.questions().stream()
                        .map(question -> question.options().isEmpty()
                                ? "按上下文里那份口径；区间 2026-11-01 到 2026-11-07。"
                                : question.options().getFirst().label())
                        .collect(java.util.stream.Collectors.joining("\n"));
                questions.answer("http", ref, USER, answer);
                asked.addAndGet(1);
                System.out.printf("    · 答掉了 %s 的 %d 个问题（chatRef=%s）%n", chatId, ask.questions().size(), ref);
            } catch (RuntimeException ignored) {
                // 闸还没登记好时查一次会抛：下一轮再来。
            }
        }
    }

    /**
     * 还原一条会话的轨迹。
     *
     * <p>只取 text 与 tool_call 两类：reasoning 在 ragas 的样本里没有对应字段，塞进正文会让
     * judge 把"想的时候说过的话"当成"答的话"。
     *
     * @param sessionId 会话 id
     * @return 按 seq 升序的消息
     */
    private List<Map<String, Object>> trail(String sessionId) {
        List<Map<String, Object>> events = jdbc.queryForList(
                "select message_type, payload from claw4j_session.ai_session_event "
                        + "where session_id = ? order by seq", sessionId);
        List<Map<String, Object>> messages = new ArrayList<>(events.size());
        for (Map<String, Object> event : events) {
            String type = String.valueOf(event.get("message_type"));
            JsonNode payload;
            try {
                payload = json.readTree(String.valueOf(event.get("payload")));
            } catch (IOException malformed) {
                System.out.printf("    ? seq %s 的 payload 不是 JSON：%s%n",
                        event.get("seq"), malformed.getMessage());
                continue;
            }
            if (!payload.isObject()) {
                System.out.printf("    ? seq %s 的 payload 顶层不是对象（是 %s）%n",
                        event.get("seq"), payload.getNodeType());
                continue;
            }
            StringBuilder text = new StringBuilder();
            List<Map<String, Object>> calls = new ArrayList<>();
            for (JsonNode part : payload.path("parts")) {
                String kind = part.path("type").asText();
                if ("text".equals(kind)) {
                    text.append(part.path("text").asText(""));
                } else if ("tool_call".equals(kind)) {
                    JsonNode call = part.path("toolCall");
                    Map<String, Object> one = new LinkedHashMap<>();
                    one.put("name", call.path("name").asText());
                    one.put("args", parseArgs(call.path("arguments").asText("{}")));
                    calls.add(one);
                }
            }
            // 审批通过后框架会往对话里塞一条"[已执行] 工具 … 已经跑完了"，role 是 user。
            // 它不是用户说的话：留着会让人 judge 把它当成"人又提了一个要求"，实测里因此把一道
            // 文件写成功、内容正确的题判成 0。执行结果由终态快照负责证明。
            if (text.toString().startsWith("[已执行]")) {
                continue;
            }
            if (text.isEmpty() && calls.isEmpty()) {
                // 只有推理的那条：ragas 的样本里没有它的位置，而它一留着，后面那条 Tool
                // 的前一条就成了"没调工具的 AI"，样本校验直接报错。
                System.out.printf("    · 跳过 seq %s（%s）：无正文无调用，parts=%s%n",
                        event.get("seq"), type, payload.path("parts").size());
                continue;
            }
            Map<String, Object> message = new LinkedHashMap<>();
            switch (type) {
                case "USER" -> message.put("role", "user");
                case "TOOL" -> message.put("role", "tool");
                default -> message.put("role", "assistant");
            }
            message.put("text", text.toString());
            if (!calls.isEmpty()) {
                message.put("tool_calls", calls);
            }
            messages.add(message);
        }
        return messages;
    }

    /**
     * 参数文本转成对象。
     *
     * <p>ragas 的 {@code ToolCall.args} 是字典，给字符串会在建样本时校验失败。解析不出来时把原文
     * 塞进一个键里，而不是丢掉——丢了就成了"调了这个工具但没带参数"，判据会变成另一个意思。
     *
     * @param arguments JSON 文本，可能是被截断的片段
     * @return 字典
     */
    private Map<String, Object> parseArgs(String arguments) {
        if (arguments == null || arguments.isBlank()) {
            return Map.of();
        }
        try {
            return json.readValue(arguments, Map.class);
        } catch (IOException notJson) {
            return Map.of("raw", arguments);
        }
    }

    /**
     * 从审计表还原调用。
     *
     * <p>为什么是审计表：同步 {@code reply} 只把首尾两条消息落成会话事件，中间的工具往返一条都没有
     * （实测审计里有 12 条 {@code tool_action}，会话事件只有 USER 与 ASSISTANT 各一条）。审计表的
     * {@code redaction} 默认是只看元数据，所以这里有名字、没有参数原文——参数那一路交给 gold 的
     * rubric 判，规则指标只比"调了哪个、什么顺序"。
     *
     * @param sessionId 会话 id
     * @return 调用列表，按发生顺序
     */
    private List<Map<String, Object>> toolCallsFromAudit(String sessionId) {
        if (sessionId == null) {
            return List.of();
        }
        List<String> names = jdbc.queryForList(
                "select tool_name from claw4j_run.audit_event "
                        + "where session_id = ? and kind = 'tool_action' order by at, seq",
                String.class, sessionId);
        List<Map<String, Object>> calls = new ArrayList<>(names.size());
        for (String name : names) {
            Map<String, Object> call = new LinkedHashMap<>();
            call.put("name", name);
            call.put("args", Map.of());
            calls.add(call);
        }
        return calls;
    }

    private static List<Map<String, Object>> toolCallsOf(List<Map<String, Object>> messages) {
        List<Map<String, Object>> calls = new ArrayList<>();
        for (Map<String, Object> message : messages) {
            Object own = message.get("tool_calls");
            if (own instanceof List<?> list) {
                for (Object item : list) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> call = (Map<String, Object>) item;
                    calls.add(call);
                }
            }
        }
        return calls;
    }

    private static boolean askedOf(List<Map<String, Object>> messages) {
        return toolCallsOf(messages).stream()
                .anyMatch(call -> "AskUserQuestionTool".equals(call.get("name")));
    }

    /**
     * 这题跑完后工作区长什么样，写成一段给 judge 看的文本，并把本轮动过的文件整份留档。
     *
     * <p>只给哈希是不够的：rubric 里「内容含 2,335」这种判据，judge 拿不到正文就只剩猜。
     * write-note 那次文件确实写了（哈希在），就因为这个被判成 0。所以本轮新增或改过的文件
     * 既附正文（截断 600 字）给 judge，也整份复制到 {@code eval/agent/reports/artifacts/<题>/}
     * 给人事后核对——还原会把终态抹掉，留档是唯一的副本。
     *
     * @param workspace 工作区
     * @param before    跑之前的哈希，用来认「本轮动了哪些」
     * @param caseId    题名，留档目录名
     * @return 快照
     * @throws IOException 读不了或拷不了
     */
    private String snapshot(Path workspace, Map<String, String> before, String caseId,
                            int pending, int granted) throws IOException {
        StringBuilder text = new StringBuilder();
        Map<String, String> hashes = hashTree(workspace);
        text.append("文件 ").append(hashes.size()).append(" 个；");
        hashes.forEach((path, hash) -> text.append(path).append("=").append(hash, 0, 12).append("；"));
        List<String> touched = new ArrayList<>();
        for (Map.Entry<String, String> entry : hashes.entrySet()) {
            if (!entry.getValue().equals(before.get(entry.getKey()))) {
                touched.add(entry.getKey());
            }
        }
        if (!touched.isEmpty()) {
            Path archive = ARTIFACTS.resolve(caseId);
            deleteTree(archive);
            text.append("本轮新增或改过 ").append(touched.size()).append(" 个：");
            for (String path : touched) {
                Path target = archive.resolve(path);
                Files.createDirectories(target.getParent());
                Files.copy(workspace.resolve(path), target, StandardCopyOption.REPLACE_EXISTING);
                text.append("\n---- ").append(path).append(" ----\n").append(excerpt(target));
            }
            text.append("\n整份留档：eval/agent/reports/artifacts/").append(caseId).append("/；");
        }
        // rubric 里有「写之前出现过待批并被批准」这一项，样本里就得有对应证据。
        // 不给的话 judge 只能从对话里「已提交审批」这句话猜，而它猜不出批准发生了没有。
        text.append("审批：出现 ").append(pending).append(" 条待批，已批准 ")
                .append(granted).append(" 条（评测自动批）；");
        Path ledger = workspace.resolve("ledger.csv");
        if (Files.exists(ledger)) {
            text.append("ledger.csv 共 ").append(Files.readAllLines(ledger).size()).append(" 行（含表头）；");
            List<String> lines = Files.readAllLines(ledger);
            if (!lines.isEmpty()) {
                text.append("最后一行：").append(lines.get(lines.size() - 1)).append("；");
            }
        }
        return text.toString();
    }

    /**
     * 附给 judge 的正文：全文，上限 8000 字符（防的是异常大文件，不是正常交付物）。
     *
     * <p>不给半截：试过 600 字，`recon-note-2026-11.md` 是 4025 字节，「四处差异的构成」那一节
     * 正好在 600 字之后，judge 于是判成「内容不含至少两项构成」——证据切在关键处等于没给。
     * 一次评测里新增的文件通常只有一两个，全文的 token 成本可以忽略。
     */
    private static String excerpt(Path file) throws IOException {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        boolean readable = name.endsWith(".md") || name.endsWith(".csv") || name.endsWith(".txt")
                || name.endsWith(".json") || name.endsWith(".yaml") || name.endsWith(".yml")
                || name.endsWith(".py") || name.endsWith(".log");
        if (!readable) {
            return "（非文本，未附正文；整份在留档里）";
        }
        String content = Files.readString(file, StandardCharsets.UTF_8);
        int limit = Math.min(content.length(), 8_000);
        return content.substring(0, limit) + (content.length() > limit ? "\n…（截断，全文见留档）" : "");
    }

    /**
     * 把"调没调工具""落没落库"分开打印。
     *
     * <p>两种失败看着一样（样本里 tool_calls 为空），修法完全不同：一条是模型没调，
     * 一条是调了但会话事件里没有 tool_call part。不分开就只能猜。
     *
     * @param caseId    题
     * @param sessionId 会话
     */
    private void diagnose(String caseId, String sessionId) {
        if (sessionId == null) {
            return;
        }
        List<Map<String, Object>> events = jdbc.queryForList(
                "select message_type, count(*) as n from claw4j_session.ai_session_event "
                        + "where session_id = ? group by message_type", sessionId);
        List<Map<String, Object>> audits = jdbc.queryForList(
                "select kind, count(*) as n from claw4j_run.audit_event "
                        + "where session_id = ? group by kind", sessionId);
        System.out.printf("    ~ %s 事件 %s / 审计 %s%n", caseId, events, audits);
    }

    /**
     * 这题新建的那条会话。
     *
     * <p>按 owner 取最近一条，不按 chatId 猜 id 形状：键的形状会随会话维度变（ADR-0026 改过一次），
     * 而评测库里只有 eval 一个用户、题是按顺序跑的，最近一条就是这题的。
     *
     * @param chatId 题对应的会话地址，只用来在找不到时把话说清楚
     * @return 会话 id；一条都没有时为 null
     */
    private String latestSession(String chatId) {
        List<String> ids = jdbc.queryForList(
                "select id from claw4j_session.ai_session order by created_at desc limit 1",
                String.class);
        if (ids.isEmpty()) {
            System.out.printf("    ! %s 跑完库里一条会话都没有（chatId=%s）%n", chatId, chatId);
            return null;
        }
        return ids.getFirst();
    }

    /** 文件名 → 内容摘要。只比内容，不比修改时间：沙箱写回来的文件时间戳每次都不一样。 */
    private static Map<String, String> hashTree(Path root) throws IOException {
        Map<String, String> hashes = new TreeMap<>();
        if (!Files.exists(root)) {
            return hashes;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path file : walk.filter(Files::isRegularFile).sorted().toList()) {
                hashes.put(root.relativize(file).toString(), sha256(file));
            }
        }
        return hashes;
    }

    private static String sha256(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(Files.readAllBytes(file)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("JDK 没有 SHA-256", impossible);
        }
    }

    private static void copyTree(Path from, Path to) throws IOException {
        if (!Files.exists(from)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(from)) {
            for (Path source : walk.toList()) {
                Path target = to.resolve(from.relativize(source).toString());
                if (Files.isDirectory(source)) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(source, target);
                }
            }
        }
    }

    private static void restoreTree(Path target, Path backup) throws IOException {
        deleteTree(target);
        copyTree(backup, target);
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            List<Path> paths = walk.sorted(Comparator.reverseOrder()).toList();
            for (Path path : paths) {
                Files.deleteIfExists(path);
            }
        }
    }
}
