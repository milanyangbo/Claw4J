package io.github.claw4j.governance.approval;

import io.github.claw4j.domain.ApprovalChoice;
import io.github.claw4j.domain.ApprovalVerdict;
import io.github.claw4j.domain.ApproverRoster;
import io.github.claw4j.domain.principal.Principal;
import io.github.claw4j.domain.port.AgentPort;
import io.github.claw4j.domain.port.Approvals;
import io.github.claw4j.domain.port.InboundMessage;
import io.github.claw4j.domain.port.OutboundMessage;
import io.github.claw4j.exec.ExecProperties;
import io.github.claw4j.exec.FrozenPlan;
import io.github.claw4j.governance.PostgresDb;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 审批这一整套状态机，在真库上跑（ADR-0057 代价一）。
 *
 * <p>为什么非要是真库：这里有一半的判据是 SQL 语义本身——「只在还挂着且没过期的那一行上落得下来」
 * 靠的是 {@code where status='pending' and expires_at > now()}，「过期」用的是<b>库的时钟</b>，
 * 一次性凭证的「允许 + 消费」是同一条语句。换成假的 {@link JdbcTemplate}，这三条就只剩
 * 「传了几个参数」可断言，那行 where 被改坏也照样绿。
 *
 * <p>不复用 {@code claw4j-app} 里那几条审批集成测试：那些验的是「接上真实模型以后一次对话跑得通」，
 * 走的是整机装配；这一份只验闸自己的规则，起了容器也只需要一张表。
 */
@DisplayName("审批：登记、判资格、落结论、叫醒")
class JdbcApprovalsTest {

    /** 一条请求等一分钟：过期那几条自己把 expires_at 改到过去，不靠等。 */
    private static final long TTL_MILLIS = 60_000;

    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(PostgresDb.IMAGE);

    private static JdbcTemplate jdbc;

    private static JdbcExecAllowlist allowlist;

    /** 与 ASK 档的默认一致：未命中白名单才问人，所以「以后都放行」是可接受的。 */
    private static final ExecProperties EXEC = ExecProperties.of(
            ExecProperties.Mode.ASK, Path.of("/tmp"), List.of());

    private final List<ApprovedPlanRunner.Approved> ran =
            Collections.synchronizedList(new ArrayList<>());

    private final List<InboundMessage> woken = Collections.synchronizedList(new ArrayList<>());

    private CountDownLatch ranLatch;

    private CountDownLatch wakeLatch;

    private JdbcApprovals approvals;

    @BeforeAll
    static void startDatabase() {
        POSTGRES.start();
        jdbc = PostgresDb.migrate(POSTGRES);
        allowlist = new JdbcExecAllowlist(jdbc);
    }

    @BeforeEach
    void setUp() {
        // 每条用例一个干净的状态：容器共用，数据不共用。
        jdbc.execute("truncate claw4j_run.approval_request, claw4j_run.exec_allowlist");
        ran.clear();
        woken.clear();
        ranLatch = new CountDownLatch(1);
        wakeLatch = new CountDownLatch(1);
        approvals = approvalGate(Duration.ofDays(30), 100_000);
    }

    @Test
    @DisplayName("登记一条：编号回得来，行是 pending，摘要脱敏后再落库")
    void askWritesAPendingRow() {
        String id = approvals.ask(new Approvals.Ask("exec-1", "zhang", "Bash", "digest-1",
                "{\"command\":\"curl -H 'phone: 13812345678'\"}",
                origin("session-a"), FrozenPlanJson.encode(new FrozenPlan("git status", "/tmp"))))
                .orElseThrow();

        Map<String, Object> row = row(id);
        assertThat(row.get("status")).isEqualTo("pending");
        assertThat(row.get("owner")).isEqualTo("zhang");
        assertThat(row.get("tool_name")).isEqualTo("Bash");
        assertThat((String) row.get("args_summary"))
                .as("手机号在库里必须已经不是原文：摘要是给人看的，不是给库留底")
                .doesNotContain("13812345678");

        Approvals.Pending pending = approvals.find(id).orElseThrow();
        assertThat(pending.status()).isEqualTo("pending");
        assertThat(pending.expired()).isFalse();
        assertThat(pending.allowAlways())
                .as("有冻结件、且这一段能落成可执行名：卡片上该给「以后都放行」")
                .isTrue();
        assertThat(pending.argsSummary()).doesNotContain("13812345678");
    }

    @Test
    @DisplayName("列待批：只列还挂着的，按发起时间倒序，能按通道地址与发起人收窄")
    void pendingListsOnlyOpenRequestsAndNarrows() {
        String first = askOn("session-a");
        String second = askOn("session-b");
        String overdue = askOn("session-c");
        expire(overdue);
        // 让先后顺序由数据决定，不靠同一毫秒的排序是否稳定。
        jdbc.update("update claw4j_run.approval_request"
                + " set requested_at = now() - interval '5 seconds' where id = ?", first);
        // 第二段对话：验 chat 这个粒度真的在过滤，而不是恒真。
        jdbc.update("update claw4j_run.approval_request set chat_ref = 'chat-2' where id = ?", second);

        List<Approvals.Pending> open = approvals.pending(Approvals.PendingQuery.all());

        assertThat(open).extracting(Approvals.Pending::id)
                .as("过期的也列出来，等于让值班的人白点一次、然后拿到 409")
                .containsExactly(second, first);
        assertThat(open.get(0).expired()).isFalse();

        assertThat(approvals.pending(Approvals.PendingQuery.inChat("chat-2")))
                .extracting(Approvals.Pending::id)
                .as("chat 是通道内的地址：这一段对话里还在等什么")
                .containsExactly(second);

        assertThat(approvals.pending(new Approvals.PendingQuery("someone-else", null, null, 10)))
                .as("按发起人收窄：别人的待批不该出现在我的名单里")
                .isEmpty();

        assertThat(approvals.pending(new Approvals.PendingQuery(null, null, null, 1)))
                .as("limit 生效：看板只取最新的几条")
                .hasSize(1);
    }

    @Test
    @DisplayName("登记时缺发起人 / 工具名 / 指纹：一条都不写，回空编号")
    void askRejectsIncompleteRequests() {
        assertThat(approvals.ask(new Approvals.Ask(null, " ", "Bash", "d", "{}", null, null))).isEmpty();
        assertThat(approvals.ask(new Approvals.Ask(null, "zhang", null, "d", "{}", null, null))).isEmpty();
        assertThat(approvals.ask(new Approvals.Ask(null, "zhang", "Bash", "  ", "{}", null, null))).isEmpty();
        assertThat(count()).isZero();
    }

    @Test
    @DisplayName("批准一次：结论落库并当场消费，然后照着冻结件真跑一遍，再叫醒那段对话")
    void allowOnceRunsTheFrozenPlanAndWakesTheConversation() throws Exception {
        String id = askOn("session-a");

        Approvals.Result result = approvals.decide(id, "boss", ApprovalChoice.ALLOW_ONCE, null);

        assertThat(result.verdict()).isEqualTo(ApprovalVerdict.GRANTED);
        assertThat(result.detail()).contains("已经批准，正在执行");

        Map<String, Object> row = row(id);
        assertThat(row.get("status")).isEqualTo("allowed");
        assertThat(row.get("decision")).isEqualTo("allow-once");
        assertThat(row.get("resolver_kind")).isEqualTo("channel");
        assertThat(row.get("resolver_id")).isEqualTo("boss");
        assertThat(row.get("consumed_at"))
                .as("批准与消费是同一条语句（ADR-0053 裁决 2）：没有第二个环节来消费")
                .isNotNull();

        assertThat(ranLatch.await(5, TimeUnit.SECONDS)).as("批准之后必须真的替模型跑一趟").isTrue();
        assertThat(ran).singleElement().satisfies(plan -> {
            assertThat(plan.approvalId()).isEqualTo(id);
            assertThat(plan.argsJson()).as("跑的是那一份冻结件，不是模型重发的参数").contains("git status");
            assertThat(plan.owner()).as("执行身份是发起人，不是审批人").isEqualTo("zhang");
            assertThat(plan.sessionKey()).isEqualTo("session-a");
        });

        assertThat(wakeLatch.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(woken).singleElement().satisfies(message -> {
            assertThat(message.text()).contains("已经跑完了").contains("exit 0");
            assertThat(message.principal().userId())
                    .as("续跑用发起人的身份：用审批人的等于「我批了就能用我的权限干」")
                    .isEqualTo("zhang");
            assertThat(message.chatId()).isEqualTo("chat-1");
        });
    }

    @Test
    @DisplayName("叫醒的目的是接着把这轮做完，不是让它答完收工")
    void theWakeUpMessageAsksToContinueTheTurn() throws Exception {
        String id = askOn("session-a");

        approvals.decide(id, "boss", ApprovalChoice.ALLOW_ONCE, null);

        assertThat(wakeLatch.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(woken).singleElement().satisfies(message -> {
            assertThat(message.text())
                    .as("末句是「如实回答用户」时，模型把它读成最后一问，同一轮剩下的步骤就没人做了")
                    .contains("接着")
                    .doesNotContain("如实回答用户");
            assertThat(message.text())
                    .as("「不要再跑一次」不能丢：这次的批准已经用掉了")
                    .contains("不要再跑一次");
        });
    }

    @Test
    @DisplayName("拒绝：理由落库，原对话收到那条理由")
    void denyStoresTheReasonAndTellsTheConversation() {
        String id = askOn("session-a");

        Approvals.Result result = approvals.decide(id, "boss", ApprovalChoice.DENY, "这条命令会删库");

        assertThat(result.verdict()).isEqualTo(ApprovalVerdict.DENIED);
        assertThat(result.detail()).contains("不会执行").contains("这条命令会删库");
        assertThat(row(id).get("status")).isEqualTo("denied");
        assertThat(row(id).get("reason")).isEqualTo("这条命令会删库");
        assertThat(woken).singleElement().satisfies(message ->
                assertThat(message.text()).contains("审批被拒").contains("这条命令会删库"));
    }

    @Test
    @DisplayName("以后都放行：结论只落一次，命令段进放行表，第二次不用再批")
    void allowAlwaysRemembersTheSegments() {
        String id = askOn("session-a");

        Approvals.Result result = approvals.decide(id, "boss", ApprovalChoice.ALLOW_ALWAYS, null);

        assertThat(result.verdict()).isEqualTo(ApprovalVerdict.GRANTED);
        assertThat(result.detail()).contains("已经持久放行");
        assertThat(row(id).get("decision")).isEqualTo("allow-always");
        assertThat(row(id).get("consumed_at"))
                .as("长期通行证不是一次用完的凭证，不该有兑现时间").isNull();
        assertThat(allowlist.hasAll(List.of("git status")))
                .as("下一次同样的命令段不必再问").isTrue();
    }

    @Test
    @DisplayName("资格不够：不在名单里的人、自己的请求，都落不下来，行仍然挂着")
    void onlyListedPeopleCanApprove() {
        String id = askOn("session-a");

        assertThat(approvals.decide(id, "lisi", ApprovalChoice.ALLOW_ONCE, null).verdict())
                .isEqualTo(ApprovalVerdict.NOT_APPROVER);
        // 自己提的、自己又恰好在名单里：先说「不能自己批」——这两档的下一步不一样。
        String mine = approvals.ask(new Approvals.Ask(null, "boss", "Bash", "digest-2",
                "{\"command\":\"git status\"}", origin("session-a"), null)).orElseThrow();
        assertThat(approvals.decide(mine, "boss", ApprovalChoice.ALLOW_ONCE, null).verdict())
                .as("自己提的自己批，等于没有审批").isEqualTo(ApprovalVerdict.SELF_APPROVAL);
        assertThat(row(id).get("status")).as("两次都没落下来").isEqualTo("pending");
        assertThat(row(mine).get("status")).isEqualTo("pending");
    }

    @Test
    @DisplayName("没有这个编号 / 没给编号：说不知道要批哪一条，不编一个结论")
    void unknownIdsAreReportedAsSuch() {
        assertThat(approvals.decide(" ", "boss", ApprovalChoice.ALLOW_ONCE, null).verdict())
                .isEqualTo(ApprovalVerdict.NOT_FOUND);
        assertThat(approvals.decide("no-such-id", "boss", ApprovalChoice.ALLOW_ONCE, null).verdict())
                .isEqualTo(ApprovalVerdict.NOT_FOUND);
        assertThat(approvals.find("no-such-id")).isEmpty();
        assertThat(approvals.find(null)).isEmpty();
    }

    @Test
    @DisplayName("点得太晚：那条落成 expired/timeout，不补批准")
    void tooLateIsExpiredNotGranted() {
        String id = askOn("session-a");
        expire(id);

        Approvals.Result result = approvals.decide(id, "boss", ApprovalChoice.ALLOW_ONCE, null);

        assertThat(result.verdict()).isEqualTo(ApprovalVerdict.EXPIRED);
        assertThat(result.detail()).contains("已经过期");
        Map<String, Object> row = row(id);
        assertThat(row.get("status")).isEqualTo("expired");
        assertThat(row.get("terminal_reason")).isEqualTo("timeout");
        assertThat(row.get("resolver_kind"))
                .as("过期不是人做的决定，别记成 channel").isEqualTo("system");
        assertThat(ran).as("没批就不许跑").isEmpty();
    }

    @Test
    @DisplayName("清扫只收已经到点的那几条")
    void expireDueSweepsOnlyWhatIsDue() {
        String due = askOn("session-a");
        String stillOpen = askOn("session-b");
        expire(due);

        assertThat(approvals.expireDue()).isEqualTo(1);
        assertThat(row(due).get("status")).isEqualTo("expired");
        assertThat(row(stillOpen).get("status")).as("还在一分钟窗口里的那条不许动").isEqualTo("pending");
        assertThat(approvals.expireDue()).as("没有新的到点行，第二次是 0").isZero();
    }

    @Test
    @DisplayName("子代理那一轮的拒绝不投回去：它拿到的拒绝已经在自己那一轮里了")
    void subagentRejectionsAreNotDelivered() {
        String id = askOn("subagent:parent-1:child-1");

        Approvals.Result result = approvals.decide(id, "boss", ApprovalChoice.DENY, null);

        assertThat(result.verdict()).isEqualTo(ApprovalVerdict.DENIED);
        assertThat(result.detail()).contains("子 Agent 或定时任务");
        assertThat(woken).isEmpty();
    }

    @Test
    @DisplayName("部署里没有 Agent：结论落得下来，但话得说清没人可告知")
    void withoutAnAgentTheConclusionIsStillStored() {
        JdbcApprovals headless = new JdbcApprovals(jdbc, new ApproverRoster(Set.of("boss")), null,
                allowlist, EXEC, List.of(), TTL_MILLIS,
                JdbcApprovals.DEFAULT_RETENTION, JdbcApprovals.DEFAULT_MAX_ROWS, runner());
        String id = headless.ask(ask()).orElseThrow();

        Approvals.Result result = headless.decide(id, "boss", ApprovalChoice.DENY, null);

        assertThat(result.detail()).contains("没有 Agent 在跑");
        assertThat(row(id).get("status")).isEqualTo("denied");
    }

    @Test
    @DisplayName("没有冻结件却选了以后都放行：什么都不改，让他改点「批准」")
    void allowAlwaysNeedsSomethingToRemember() {
        String id = approvals.ask(new Approvals.Ask(null, "zhang", "querySales", "digest-9",
                "{\"sql\":\"select 1\"}", origin("session-a"), null)).orElseThrow();

        Approvals.Result result = approvals.decide(id, "boss", ApprovalChoice.ALLOW_ALWAYS, null);

        assertThat(result.verdict()).isEqualTo(ApprovalVerdict.NOT_APPLICABLE);
        assertThat(result.detail()).contains("不接受“以后都放行”");
        assertThat(row(id).get("status")).as("那条请求还挂着，等他换个档位").isEqualTo("pending");
    }

    @Test
    @DisplayName("批准之后执行失败：结论已经用掉，叫醒文案说清没成、别再自己重试")
    void failedExecutionIsReportedNotSwallowed() throws Exception {
        approvals = new JdbcApprovals(jdbc, new ApproverRoster(Set.of("boss")), agent(),
                allowlist, EXEC, List.of(), TTL_MILLIS,
                JdbcApprovals.DEFAULT_RETENTION, JdbcApprovals.DEFAULT_MAX_ROWS, plan -> {
                    throw new IllegalStateException("沙箱拒绝");
                });
        String id = askOn("session-a");

        assertThat(approvals.decide(id, "boss", ApprovalChoice.ALLOW_ONCE, null).verdict())
                .isEqualTo(ApprovalVerdict.GRANTED);

        assertThat(wakeLatch.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(woken).singleElement().satisfies(message -> {
            assertThat(message.text()).contains("执行失败").contains("重试要重新发起审批");
            assertThat(message.text())
                    .as("这一件失败不等于整轮结束：剩下该做的继续做")
                    .contains("别的该做的继续做");
        });
        assertThat(row(id).get("status"))
                .as("失败也只进审计，不改终态").isEqualTo("allowed");
    }

    @Test
    @DisplayName("按保留期删：这张表以前只进不出")
    void purgesRowsOlderThanRetention() {
        String stale = approvals.ask(ask("session-old")).orElseThrow();
        // 判定用的是库的时钟，所以把时间改到过去，不等 JVM 睡三天。
        jdbc.update("update claw4j_run.approval_request set requested_at = now() - interval '3 days'"
                + " where id = ?", stale);
        approvals.ask(ask("session-new")).orElseThrow();

        approvalGate(Duration.ofDays(1), 100_000).prune();

        assertThat(rowsWithId(stale)).as("3 天前那条配 1 天保留期，该没了").isZero();
        assertThat(count()).as("新的那条留着").isEqualTo(1);
    }

    @Test
    @DisplayName("超过行数上限按 seq 删最旧的：上限是一个确定的位置，不是 count(*)")
    void capsRowsAtConfiguredMaximum() {
        String oldest = approvals.ask(ask("session-1")).orElseThrow();
        approvals.ask(ask("session-2")).orElseThrow();
        approvals.ask(ask("session-3")).orElseThrow();

        approvalGate(Duration.ofDays(30), 2).prune();

        assertThat(count()).isEqualTo(2);
        assertThat(rowsWithId(oldest)).as("删的是最旧那条，不是最新的").isZero();
    }

    private JdbcApprovals approvalGate(Duration retention, int maxRows) {
        return new JdbcApprovals(jdbc, new ApproverRoster(Set.of("boss")), agent(),
                allowlist, EXEC, List.of(), TTL_MILLIS, retention, maxRows, runner());
    }

    private int rowsWithId(String id) {
        Integer rows = jdbc.queryForObject(
                "select count(*) from claw4j_run.approval_request where id = ?", Integer.class, id);
        return rows == null ? 0 : rows;
    }

    private String askOn(String sessionKey) {
        return approvals.ask(ask(sessionKey)).orElseThrow();
    }

    private static Approvals.Ask ask() {
        return ask("session-a");
    }

    private static Approvals.Ask ask(String sessionKey) {
        return new Approvals.Ask("exec-1", "zhang", "Bash", "digest-1",
                "{\"command\":\"git status\"}", origin(sessionKey),
                FrozenPlanJson.encode(new FrozenPlan("git status", "/tmp")));
    }

    private static Approvals.Origin origin(String sessionKey) {
        return new Approvals.Origin(sessionKey, "http", "chat-1", new Principal("zhang"));
    }

    private Map<String, Object> row(String id) {
        return jdbc.queryForMap("select status, decision, terminal_reason, resolver_kind,"
                + " resolver_id, consumed_at, reason, owner, tool_name, args_summary"
                + " from claw4j_run.approval_request where id = ?", id);
    }

    private int count() {
        Integer rows = jdbc.queryForObject(
                "select count(*) from claw4j_run.approval_request", Integer.class);
        return rows == null ? 0 : rows;
    }

    /**
     * 把它改成「一分钟前就过期了」：判定用的是库的时钟，所以改库里的值，不等 JVM 睡一觉。
     *
     * <p>{@code requested_at} 要一起往前挪：{@code ck_approval_request_times} 钉着
     * {@code expires_at >= requested_at}，只改一边是一条不合法的时间线。
     */
    private void expire(String id) {
        jdbc.update("update claw4j_run.approval_request"
                + " set requested_at = now() - interval '2 minutes',"
                + " expires_at = now() - interval '1 minute' where id = ?", id);
    }

    private AgentPort agent() {
        return new AgentPort() {
            @Override
            public OutboundMessage reply(InboundMessage message) {
                woken.add(message);
                wakeLatch.countDown();
                return null;
            }

            @Override
            public void stream(InboundMessage message, Consumer<OutboundMessage> onChunk) {
                reply(message);
            }
        };
    }

    private ApprovedPlanRunner runner() {
        return plan -> {
            ran.add(plan);
            ranLatch.countDown();
            return "exit 0";
        };
    }
}
