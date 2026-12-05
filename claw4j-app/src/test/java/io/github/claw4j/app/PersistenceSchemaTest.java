package io.github.claw4j.app;

import io.github.claw4j.governance.approval.JdbcApprovals;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.github.claw4j.governance.audit.AuditErrorCode;
import io.github.claw4j.governance.audit.AuditEvent;
import io.github.claw4j.governance.audit.AuditProperties;
import io.github.claw4j.governance.audit.AuditLedger;
import io.github.claw4j.agent.intent.JdbcStandingIntents;
import io.github.claw4j.agent.intent.StandingIntent;
import io.github.claw4j.agent.intent.StandingIntents;
import io.github.claw4j.agent.progress.JdbcProgressCards;
import io.github.claw4j.agent.progress.ProgressCards;
import io.github.claw4j.agent.session.SessionKeys;

import java.time.Instant;
import java.util.UUID;
import io.github.claw4j.agent.session.SessionSchema;
import io.github.claw4j.domain.ApproverRoster;
import io.github.claw4j.domain.ContextKeys;
import io.github.claw4j.domain.ApproverRoster;
import io.github.claw4j.domain.port.Approvals;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 会话目标、审批、审计那几条 SQL 真跑在 Postgres 上（A01）。
 *
 * <p>主链路那份（{@code ChatPipelineTest}）用内存版存储，验的是什么时候开 run、什么时候收尾。
 * 这里验的是库真的会落成那样：表在 {@code claw4j_run}、{@code claw4j_session} 下而不是 public，
 * 状态受 check 约束，同一 run 内 {@code seq} 唯一。这几条错了都不报错，写错 schema 是插入失败
 * 被降级吞掉，写错约束是什么状态都存得进去，而审计存在的理由恰恰是能答出做到第几步。
 *
 * <p>迁移也由这里跑：表是那几份基线建的，用 {@link Flyway} 而不是手写 DDL。
 */
@Testcontainers
class PersistenceSchemaTest {

    /** 用 pgvector 镜像：同一批迁移里的 {@code V1__schema.sql} 要 {@code create extension vector}。 */
    @Container
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("pgvector/pgvector:pg16");

    private static JdbcTemplate jdbc;

    /**
     * 两个形状合法（64 位十六进制）但不同的指纹。
     *
     * <p>用真形状而不是 {@code "d1"}：基线给这一列定了 {@code varchar(64)}，
     * 拿短串测的话，"列宽够不够放一个真指纹"这件事永远测不到。
     */
    private static final String DIGEST = "a".repeat(64);

    private static final String OTHER_DIGEST = "b".repeat(64);

    @BeforeAll
    static void migrate() {
        jdbc = PostgresDb.migrate(POSTGRES);
    }

    @BeforeEach
    void freshTables() {
        // 只清还在的表（ADR-0029 修订：身份层只剩框架那两张）。
        jdbc.update("delete from claw4j_session.ai_session");
        jdbc.update("delete from claw4j_run.approval_request");
        // 审计也要清：上限那条用例会插十万行，留着会让"30 天只留一条"的断言看到别人的行。
        jdbc.update("delete from claw4j_run.audit_event");
        // allow-always 的条目是部署级配置，跨用例串起来会让"第一次要问"的断言直接绿掉。
        jdbc.update("delete from claw4j_run.exec_allowlist");
        // 进度卡与意图跟着会话走：不清的话，上一条用例的卡会出现在下一条的读回里。
        jdbc.update("delete from claw4j_session.session_progress_cards");
        jdbc.update("delete from claw4j_session.standing_intents");
    }

    @Test
    @DisplayName("claw4j_run 里只有这几张表：run 与 step 都不在")
    void migrationLeavesOnlyTheTablesThatSurvived() {
        // 审计视图长在 step 上，随 step 一起删；会话级额度表也没有了。
        // 这条断言存在的理由是"兼容层"那个诱惑：留一张空表"以防有人要查历史"，
        // 下一个人就会往里加一列。历史在 audit_event 上，不在 step 上。
        // exec_allowlist：它不属于"某一轮"，是部署级的 allow-always 条目
        // （ADR-0030），所以留在这个 schema 里而不是跟 run 一起走。
        // execution_decision_fact：审批与执行的交接（ADR-0037 票 05），一轮之内的一次调用一条，
        // 取走即删——它不是"历史"，所以不会长大到需要保留期之外的东西。
        // audit_identity_key：消息审计的假名密钥（ADR-0037 票 04），单行——换密钥等于换一套假名，
        // 所以它必须只有一行，放在这里也提醒读的人"这张表不该长"。
        // agent_usage_window：账号级的 token 额度（ADR-0059），一人一行、换窗口就地重置。
        // 它不属于"某一轮"（额度按人算、跨轮累计），也不留历史——历史在 audit_event 与
        // claw4j.model.tokens 指标上。
        // prompt_archive：被截断的整份提示词（ADR-0063），只在显式打开存档时才有行。
        // 表在这里是因为结构属于迁移，开关属于部署——"打开开关那一刻才发现没建表"是另一种故障。
        assertThat(jdbc.queryForList(
                "select table_name from information_schema.tables where table_schema = 'claw4j_run'"
                        + " order by table_name", String.class))
                .as("run 只是一轮的句柄（ADR-0027），不落表")
                .containsExactly("agent_schedule", "agent_usage_window", "approval_request", "audit_event",
                        "audit_identity_key", "exec_allowlist", "execution_decision_fact", "prompt_archive");

        // 名字也是契约（ADR-0038）：这一格是"哪一次执行"。四张表都叫 execution_id，
        // 旧名一个都不剩——留着的话，读的人会以为我们也有一层"可能跨轮共享的关联"。
        assertThat(jdbc.queryForList(
                "select table_name || '.' || column_name from information_schema.columns"
                        + " where table_schema = 'claw4j_run' and column_name in ('run_id', 'execution_id')"
                        + " order by table_name", String.class))
                .as("四张表都是 execution_id，run_id 一个都不剩")
                .containsExactly("approval_request.execution_id", "audit_event.execution_id",
                        "execution_decision_fact.execution_id", "prompt_archive.execution_id");
    }

    @Test
    @DisplayName("会话身份层那四张表已经不在库里：迁移删干净，不留空壳")
    void theLegacySessionIdentityTablesAreGone() {
        assertThat(jdbc.queryForList(
                "select table_name from information_schema.tables"
                        + " where table_schema = 'claw4j_session'"
                        + " and table_name in ('session_nodes', 'session_windows',"
                        + " 'conversations', 'session_conversations')", String.class))
                .as("留着空表等于留一个邀请：下一个人会往里加一列，而读侧早就不认它了")
                .isEmpty();

        assertThat(jdbc.queryForList(
                "select table_name from information_schema.tables"
                        + " where table_schema = 'claw4j_session' order by table_name", String.class))
                .as("会话这一层只剩框架那两张、进度卡与意图（ADR-0029 修订）")
                .containsExactly("ai_session", "ai_session_event", "ai_session_index",
                        "session_progress_cards", "standing_intents");
    }

    @Test
    @DisplayName("审批行上有一列冻结计划，jsonb 且允许为空")
    void approvalRowCarriesAFrozenPlan() {
        // 允许为空是必须的：除 exec 之外的审批（工具名 + 参数指纹）没有"一条命令"可冻结，
        // 非 exec 的审批不写它。为空时按"说不清批的是哪条命令"处理——不放行。
        assertThat(jdbc.queryForObject("select data_type from information_schema.columns"
                + " where table_schema = 'claw4j_run' and table_name = 'approval_request'"
                + " and column_name = 'frozen_plan'", String.class))
                .isEqualTo("jsonb");
        assertThat(jdbc.queryForObject("select is_nullable from information_schema.columns"
                + " where table_schema = 'claw4j_run' and table_name = 'approval_request'"
                + " and column_name = 'frozen_plan'", String.class))
                .isEqualTo("YES");
    }

    @Test
    @DisplayName("consumed_by 的注释说的是批准人，不是「谁把批准执行掉」")
    void theConsumedByColumnSaysWhoApprovedIt() {
        // 票 02 之后「用掉」就是批准本身：落 allowed 的那条 SQL 里一起写 consumed_at / consumed_by。
        // 注释停在旧模型里的话，读库的人会去找一个并不存在的「兑付方」，而那一栏永远是空的。
        // 断言读的是库里真实的注释（V9 写的），不是源码里的字符串——注释漂移只有这里看得见。
        assertThat(jdbc.queryForObject(
                "select col_description('claw4j_run.approval_request'::regclass,"
                        + " (select attnum from pg_attribute"
                        + " where attrelid = 'claw4j_run.approval_request'::regclass"
                        + " and attname = 'consumed_by'))", String.class))
                .as("这一列记的是批准人")
                .contains("批准人");
    }

    @Test
    @DisplayName("额度不再按会话累计：agent_session_budget 这张表不存在")
    void theSessionBudgetTableIsGone() {
        assertThat(jdbc.queryForObject(
                "select count(*) from information_schema.tables where table_schema = 'claw4j_run'"
                        + " and table_name = 'agent_session_budget'", Integer.class))
                .as("表还在就说明有人又把它建回来了")
                .isZero();
    }

    @Test
    @DisplayName("审批表五态与终态列绑在一起：未知状态、批了没时间、过期没说为什么，都进不去")
    void approvalRequestPinsItsStatusAndDecision() {
        jdbc.update("insert into claw4j_run.approval_request"
                        + " (id, owner, tool_name, status, expires_at)"
                        + " values ('ap-pending', 'u-1', 'sendEmail', 'pending', now() + interval '10 minutes')");

        assertThatThrownBy(() -> jdbc.update("insert into claw4j_run.approval_request"
                + " (id, owner, tool_name, status, expires_at)"
                + " values ('ap-maybe', 'u-1', 'sendEmail', 'maybe', now() + interval '10 minutes')"))
                .as("未知状态必须被拒")
                // 两条都可能先触发：status 那条词表约束，与 state 那条穷举五态的约束，
                // 对一个未知值都会拒。PG 的检查顺序不属于契约，钉死其中一条会让这条用例
                // 在"约束重排"时无谓地红，而它真正要守的是"未知状态进不来"。
                .hasMessageContaining("ck_approval_request_");

        assertThatThrownBy(() -> jdbc.update("insert into claw4j_run.approval_request"
                + " (id, owner, tool_name, status, expires_at)"
                + " values ('ap-allowed-no-time', 'u-1', 'sendEmail', 'allowed',"
                + " now() + interval '10 minutes')"))
                .as("批了但没批：没有结论时间的 allowed 追不回来")
                .hasMessageContaining("ck_approval_request_state");

        assertThatThrownBy(() -> jdbc.update("insert into claw4j_run.approval_request"
                + " (id, owner, tool_name, status, expires_at, resolved_at)"
                + " values ('ap-pending-with-time', 'u-1', 'sendEmail', 'pending',"
                + " now() + interval '10 minutes', now())"))
                .as("还挂着的请求不该有结论时间")
                .hasMessageContaining("ck_approval_request_state");

        assertThatThrownBy(() -> jdbc.update("insert into claw4j_run.approval_request"
                + " (id, owner, tool_name, status, decision, terminal_reason, resolved_at,"
                + " resolver_kind, expires_at)"
                + " values ('ap-expired-says-user', 'u-1', 'sendEmail', 'expired', 'deny',"
                + " 'user', now(), 'system', now() + interval '10 minutes')"))
                .as("过期只能由超时结束：写 user 等于说有人做过决定")
                .hasMessageContaining("ck_approval_request_state");

        // 只撞 consumed 那一条：allow-always 本来就该有结论时间，但不该带兑现时间。
        assertThatThrownBy(() -> jdbc.update("insert into claw4j_run.approval_request"
                + " (id, owner, tool_name, status, decision, terminal_reason, resolved_at,"
                + " resolver_kind, consumed_at, consumed_by, expires_at)"
                + " values ('ap-always-consumed', 'u-1', 'sendEmail', 'allowed', 'allow-always',"
                + " 'user', now(), 'channel', now(), 'u-1', now() + interval '10 minutes')"))
                .as("只有 allow-once 会被兑现：长期批准没有「用掉」这回事")
                .hasMessageContaining("ck_approval_request_consumed");

        assertThatThrownBy(() -> jdbc.update("insert into claw4j_run.approval_request"
                + " (id, owner, tool_name, status, requested_at, expires_at)"
                + " values ('ap-backwards', 'u-1', 'sendEmail', 'pending', now(),"
                + " now() - interval '1 minute')"))
                .as("过期点早于请求时间：那条批准一出生就过期，只可能是算错了")
                .hasMessageContaining("ck_approval_request_times");
    }

    @Test
    @DisplayName("清扫只把到点的 pending 落成 expired：没到点的不动，已经有结论的也不动")
    void theSweepClosesOnlyOverduePendingRows() {
        // 三条：到点的 pending、没到点的 pending、已经 allowed 但时间同样过去了。
        // 第三条是关键——清扫按 status 过滤，不是按时间过滤；否则一次清扫会把
        // 所有"批准过、也已到期"的行从 allowed 改成 expired，而那条批准原本是有效的。
        jdbc.update("insert into claw4j_run.approval_request"
                + " (id, owner, tool_name, status, requested_at, expires_at)"
                + " values ('ap-due', 'u-1', 'sendEmail', 'pending',"
                + " now() - interval '11 minutes', now() - interval '1 minute')");
        jdbc.update("insert into claw4j_run.approval_request"
                + " (id, owner, tool_name, status, expires_at)"
                + " values ('ap-later', 'u-1', 'sendEmail', 'pending', now() + interval '10 minutes')");
        jdbc.update("insert into claw4j_run.approval_request"
                + " (id, owner, tool_name, status, decision, terminal_reason, requested_at,"
                + " resolved_at, resolver_kind, expires_at)"
                + " values ('ap-allowed', 'u-1', 'sendEmail', 'allowed', 'allow-once', 'user',"
                + " now() - interval '11 minutes', now() - interval '10 minutes', 'channel',"
                + " now() - interval '1 minute')");

        int expired = ledger(Duration.ofMinutes(10)).expireDue();

        assertThat(expired).as("只有那一条到点的 pending").isEqualTo(1);
        assertThat(jdbc.queryForObject("select status from claw4j_run.approval_request where id = 'ap-due'",
                String.class)).isEqualTo("expired");
        assertThat(jdbc.queryForMap("select decision, terminal_reason, resolver_kind"
                + " from claw4j_run.approval_request where id = 'ap-due'"))
                .as("过期在结论上是拒绝、原因是超时、判定者是系统")
                .containsEntry("decision", "deny")
                .containsEntry("terminal_reason", "timeout")
                .containsEntry("resolver_kind", "system");
        assertThat(jdbc.queryForObject("select status from claw4j_run.approval_request where id = 'ap-later'",
                String.class)).as("还没到点的不该被写").isEqualTo("pending");
        assertThat(jdbc.queryForObject("select status from claw4j_run.approval_request where id = 'ap-allowed'",
                String.class)).as("已经有结论的行不动它").isEqualTo("allowed");
    }

    /**
     * 有效批准的口径：这个人、这个工具、这一种参数、还没过期、批不是拒、还没兑现，六条同时成立。
     *
     * <p>每一条都单独立了一行，任意一条写错都只表现成拦了本该放行的，或者放了本该拦的，两种
     * 都不报错。过期那一条尤其容易写成读出来再在 Java 里比，那样判的是 JVM 的时钟，
     * 而 {@code expires_at} 是库的时间。
     *
     * <p>参数那一条是 P02 的核心：只按工具名批的话，批了发一封给张三的邮件同时放行了发给全公司。
     * 指纹变了就是另一次，必须重新批。
     */
    /** 审批装配：这一层验的是 SQL 与约束，名单与卡片都不参与。 */
    private static JdbcApprovals ledger(Duration ttl) {
        return new JdbcApprovals(jdbc, new ApproverRoster(java.util.Set.of("approver-1")),
                null, null, null, java.util.List.of(), ttl.toMillis(),
                JdbcApprovals.DEFAULT_RETENTION, JdbcApprovals.DEFAULT_MAX_ROWS, plan -> "");
    }

    /**
     * 登记一条待批请求：过期点由库的时钟算，摘要原样存下来（审批人要能看见自己批的是什么）。
     *
     * <p>过期点这里断言"大致在十分钟之后"而不是精确值：它是 {@code now() + interval}，
     * 精确值只有库自己知道。判据取的是"它确实按配置算，而不是一个写死的默认值"——
     * 传 3 分钟进去，就该出来 3 分钟。
     */
    @Test
    @DisplayName("登记的待批请求带上参数摘要，过期点按配置算，不按表上的默认值")
    void anAskedApprovalCarriesArgsSummaryAndConfiguredExpiry() {
        Approvals ledger = ledger(Duration.ofMinutes(3));

        String id = ledger.ask(new Approvals.Ask("run-x", "u-1", "sendEmail", DIGEST,
                "{\"to\":\"zhang@example.com\"}", null)).orElseThrow();

        Long minutes = jdbc.queryForObject("select round(extract(epoch from (expires_at - now())) / 60)"
                + " from claw4j_run.approval_request where id = ?", Long.class, id);
        assertThat(minutes).as("传 3 分钟就该是 3 分钟，不是表上那个写死的默认值").isEqualTo(3L);
        assertThat(jdbc.queryForObject("select args_summary from claw4j_run.approval_request"
                + " where id = ?", String.class, id)).contains("zhang@example.com");
        assertThat(jdbc.queryForObject("select status from claw4j_run.approval_request"
                + " where id = ?", String.class, id)).isEqualTo("pending");
    }

    // ---------------------------------------------------------------- 审计（P07）

    @Test
    @DisplayName("审计按 30 天与 10 万行清：一个按时钟，一个按账本序号")
    void theAuditLedgerPrunesByAgeAndSize() {
        jdbc.update("insert into claw4j_run.audit_event"
                + " (event_id, kind, action, status, actor, execution_id, source_id, source_sequence, at)"
                + " values ('e-old', 'agent_run', 'agent.run.started',"
                + " 'started', 'u-1', 'run-1', 'legacy:e-old', 1, now() - interval '31 days')");
        jdbc.update("insert into claw4j_run.audit_event"
                + " (event_id, kind, action, status, actor, execution_id, source_id, source_sequence)"
                + " values ('e-fresh', 'agent_run', 'agent.run.started',"
                + " 'started', 'u-1', 'run-2', 'legacy:e-fresh', 1)");

        AuditLedger.Report aged = new AuditLedger(jdbc, null).prune();

        assertThat(aged.expired()).as("31 天前那一条").isEqualTo(1);
        assertThat(jdbc.queryForList("select event_id from claw4j_run.audit_event", String.class))
                .as("30 天内不动").containsExactly("e-fresh");

        // ---- 10 万行上限。一条 SQL 插进去，比循环十万次快得多。
        jdbc.update("delete from claw4j_run.audit_event");
        jdbc.update("insert into claw4j_run.audit_event"
                + " (event_id, kind, action, status, execution_id, actor, source_id, source_sequence)"
                + " select 'bulk-' || g, 'agent_run', 'agent.run.started',"
                + " 'started', 'run-bulk', 'agent-bulk', 'bulk:' || g, 1"
                + " from generate_series(1, 100001) g");

        Long highest = jdbc.queryForObject("select max(seq) from claw4j_run.audit_event", Long.class);

        AuditLedger.Report capped = new AuditLedger(jdbc, null).prune();

        assertThat(capped.overLimit()).as("多出来的正好一条").isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from claw4j_run.audit_event", Integer.class))
                .as("留下 10 万条")
                .isEqualTo(100000);
        assertThat(jdbc.queryForObject("select min(seq) from claw4j_run.audit_event", Long.class))
                .as("留下的是 seq 最大的 10 万条：按 at 删的话同一秒里会随机丢，"
                        + "而账本上限本来该是一个确定的位置")
                .isEqualTo(highest - 99_999);
        assertThat(jdbc.queryForObject("select max(seq) from claw4j_run.audit_event", Long.class))
                .isEqualTo(highest);
    }

    @Test
    @DisplayName("错误码是 OpenClaw 的九项闭合词表：枚举里的值都写得进去，旧词写不进去")
    void theErrorCodeVocabularyIsClosed() {
        // 词表逐字照 OpenClaw 的 {@code AuditEventErrorCodeSchema}
        // （{@code packages/gateway-protocol/src/schema/audit.ts:27}）。这条断言的理由不是多一条
        // 约束，而是按 error_code 过滤时词表外的值一个都命中不了，而它的缺席看起来像没发生过。
        //
        // 两头都要验。只验旧词写不进去的话，把枚举值改成旧词，这条测试照样是绿的，它压根没读枚举；
        // 只验枚举里的都写得进去的话，约束被删了也照样是绿的。
        for (AuditErrorCode code : AuditErrorCode.values()) {
            if (code.column().startsWith("message_")) {
                // 消息那三个码只出现在 kind=message 的行上（ADR-0037 票 04）：下面单独试。
                continue;
            }
            boolean runLevel = code.column().startsWith("run_");
            // 状态由码推出来，而不是一律 blocked：终态与码必须配对（ADR-0037 票 01），
            // 一律写 blocked 的话除了 run_blocked / tool_blocked 全都撞约束。
            String status = code.column().endsWith("_failed") ? "failed"
                    : code.column().endsWith("_cancelled") ? "cancelled"
                    : code.column().endsWith("_timed_out") ? "timed_out"
                    : code.column().endsWith("_blocked") ? "blocked"
                    : "unknown";
            jdbc.update("insert into claw4j_run.audit_event"
                            + " (event_id, kind, action, status, error_code, execution_id, actor,"
                            + " source_id, source_sequence)"
                            + " values (?, ?, ?, ?, ?, 'run-1', 'agent-1', ?, 1)",
                    "e-" + code.column(),
                    runLevel ? "agent_run" : "tool_action",
                    runLevel ? "agent.run.finished" : "tool.action.finished",
                    status,
                    code.column(),
                    "code:" + code.column());
        }

        // 消息失败码写进消息行：它不在运行/工具那九个里，扩词表这件事本身要被钉住。
        // 通道 / 对话类别 / 失败阶段三格在消息行上必填，所以夹具也照它的必填形状写。
        jdbc.update("insert into claw4j_run.audit_event"
                + " (event_id, kind, action, status, error_code, actor, source_id, source_sequence,"
                + " direction, channel, conversation_kind, message_outcome, failure_stage)"
                + " values ('e-msg-failed', 'message', 'message.outbound.finished', 'failed',"
                + " 'message_delivery_failed', 'agent-1', 'code:message_delivery_failed', 1,"
                + " 'outbound', 'http', 'direct', 'failed', 'platform_send')");

        assertThatThrownBy(() -> jdbc.update("insert into claw4j_run.audit_event"
                + " (event_id, kind, action, status, error_code, execution_id, source_id, source_sequence,"
                + " actor)"
                + " values ('e-old-word', 'tool_action', 'tool.action.finished',"
                + " 'blocked', 'policy_denied', 'run-1', 'code:policy_denied', 1, 'agent-1')"))
                .as("这是换词表之前的值，现在不在词表里")
                .hasMessageContaining("ck_audit_event_error_code");

        // 消息那三个码由上面那一行消息事件覆盖（它们只能出现在 kind=message 上），
        // 所以这里数的是"运行 + 工具九个码各一行"加"消息一行"。
        assertThat(jdbc.queryForObject(
                "select count(*) from claw4j_run.audit_event where error_code is not null",
                Integer.class))
                .as("运行与工具的词各一行，消息三个码靠上面那一行代表")
                .isEqualTo(AuditErrorCode.values().length - 2);
    }

    @Test
    @DisplayName("execution_id 必填：没有轮次的事件落不下去，账本连 SQL 都不发")
    void anAuditEventWithoutAnExecutionIdDoesNotLand() {
        // 它的事件 schema 里这一格是 NonEmptyString
        // （{@code packages/gateway-protocol/src/schema/audit.ts:56}）。这一条两头都验：
        // 库拒绝空值；账本在没有编号时直接跳过，否则每一行都撞约束，write_errors 会一直涨，
        // 把没有归属错报成库坏了。
        jdbc.update("insert into claw4j_run.audit_event"
                + " (event_id, kind, action, status, execution_id, actor, source_id, source_sequence)"
                + " values ('e-with-run', 'agent_run', 'agent.run.started',"
                + " 'started', 'run-1', 'agent-1', 'legacy:e-with-run', 1)");

        assertThatThrownBy(() -> jdbc.update("insert into claw4j_run.audit_event"
                + " (event_id, kind, action, status, actor, source_id, source_sequence)"
                + " values ('e-no-run', 'agent_run', 'agent.run.started', 'started',"
                + " 'agent-1', 'legacy:e-no-run', 1)"))
                .as("没有 execution_id 的运行行会被库拒绝（消息行是唯一允许没有 execution_id 的）")
                .hasMessageContaining("ck_audit_event_execution_required");

        // 断言计数而不是行数：行数在"跳过"和"撞约束失败"两种情况下都一样（都是 1），
        // 只有 skipped 与 write_errors 的分布能说明是哪一种。这条区分就是"没有归属"与"库坏了"的边界。
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        new AuditLedger(jdbc, registry).record(AuditEvent.runStarted(AuditEvent.Scope.empty()));

        assertThat(registry.find(AuditLedger.SKIPPED).counter())
                .as("计入了 skipped").isNotNull();
        assertThat(registry.find(AuditLedger.SKIPPED).counter().count()).isEqualTo(1.0);
        assertThat(registry.find(AuditLedger.WRITE_ERRORS).counter())
                .as("不是写失败——把它记成故障会让一次正常的子链调用看起来像库挂了")
                .isNull();
        assertThat(jdbc.queryForObject("select count(*) from claw4j_run.audit_event", Integer.class))
                .as("那一行没有落库").isEqualTo(1);
    }
    // ---------------------------------------------------------------- 进度卡（票 01）

    @Test
    @DisplayName("进度卡整卡替换、revision 每次 +1（票 01）")
    void progressCardIsReplacedWholesale() {
        ProgressCards cards = new JdbcProgressCards(jdbc, "claw4j_session");

        cards.save("s-1", new ProgressCards.Write(null, List.of(
                new ProgressCards.Step("核对表结构", ProgressCards.Status.IN_PROGRESS)), null));
        cards.save("s-1", new ProgressCards.Write(null, List.of(
                new ProgressCards.Step("生成报告", ProgressCards.Status.IN_PROGRESS),
                new ProgressCards.Step("交差", ProgressCards.Status.PENDING)), null));

        ProgressCards.Card card = cards.of("s-1").orElseThrow();
        assertThat(card.revision()).isEqualTo(2);
        assertThat(card.steps()).hasSize(2);
        assertThat(card.steps().getFirst().step())
                .as("整卡替换：上一次那一步不该残留")
                .isEqualTo("生成报告");
    }

    @Test
    @DisplayName("清空保留墓碑：行还在、内容为空、revision 再 +1（票 01）")
    void progressCardClearLeavesTombstone() {
        ProgressCards cards = new JdbcProgressCards(jdbc, "claw4j_session");
        cards.save("s-1", new ProgressCards.Write(null, List.of(
                new ProgressCards.Step("核对表结构", ProgressCards.Status.PENDING)), null));

        cards.save("s-1", new ProgressCards.Write(null, List.of(), null));

        assertThat(cards.of("s-1")).as("读的一侧只看到\"没有卡\"").isEmpty();
        assertThat(jdbc.queryForObject(
                "select count(*) from claw4j_session.session_progress_cards where session_key = 's-1'",
                Integer.class))
                .as("清空不是删行：墓碑留着，版本号才不会回到原点")
                .isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "select revision from claw4j_session.session_progress_cards where session_key = 's-1'",
                Integer.class)).isEqualTo(2);
    }

    @Test
    @DisplayName("版本不符不覆盖：第二个写入者拿到当前那份（票 01）")
    void progressCardStaleRevisionIsNotOverwritten() {
        ProgressCards cards = new JdbcProgressCards(jdbc, "claw4j_session");
        cards.save("s-1", new ProgressCards.Write(null, List.of(
                new ProgressCards.Step("第一步", ProgressCards.Status.PENDING)), null));

        ProgressCards.Outcome first = cards.save("s-1", new ProgressCards.Write(null, List.of(
                new ProgressCards.Step("第二步", ProgressCards.Status.PENDING)), 1L));
        ProgressCards.Outcome second = cards.save("s-1", new ProgressCards.Write(null, List.of(
                new ProgressCards.Step("第三步", ProgressCards.Status.PENDING)), 1L));

        assertThat(first).isInstanceOf(ProgressCards.Outcome.Saved.class);
        assertThat(second).isInstanceOf(ProgressCards.Outcome.Stale.class);
        assertThat(cards.of("s-1").orElseThrow().steps().getFirst().step())
                .as("过期的那个写入者不能覆盖新的一版")
                .isEqualTo("第二步");
    }

    // ---------------------------------------------------------------- 意图（票 02）

    @Test
    @DisplayName("意图触发一次就进冷却，冷却内不再算候选（票 02）")
    void intentFiresOnceThenCoolsDown() {
        StandingIntents intents = new JdbcStandingIntents(jdbc, "claw4j_session");
        Instant now = Instant.now();
        StandingIntent created = intents.create(new StandingIntents.New("alice",
                "确认是签约数还是活跃数", "客户数", null, null, "alice",
                now.plus(Duration.ofDays(90)), 3, 86_400, "s-1"));

        assertThat(intents.eligible("alice", "http", "alice", now, 256, null))
                .as("刚建的直接 armed，能参与匹配")
                .hasSize(1);
        assertThat(intents.fire(created.id(), now)).isTrue();
        assertThat(intents.eligible("alice", "http", "alice", now.plusSeconds(1), 256, null))
                .as("冷却靠那条 update 的 where 判，不靠调用方记得")
                .isEmpty();
        assertThat(intents.fire(created.id(), now.plusSeconds(1)))
                .as("冷却中再记一次必须失败：否则同一句话会提醒两遍")
                .isFalse();
        assertThat(intents.list("alice").getFirst().fireCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("预算用完转 done：max_fires=1 时触发一次就不再是候选（票 02）")
    void intentStopsAfterFireBudget() {
        StandingIntents intents = new JdbcStandingIntents(jdbc, "claw4j_session");
        Instant now = Instant.now();
        StandingIntent created = intents.create(new StandingIntents.New("alice",
                "只提醒一次", "客户数", null, null, "alice",
                now.plus(Duration.ofDays(90)), 1, 0, "s-1"));

        assertThat(intents.fire(created.id(), now)).isTrue();

        assertThat(intents.eligible("alice", "http", "alice", now.plusSeconds(1), 256, null))
                .as("次数用完了就不该再参与匹配")
                .isEmpty();
        assertThat(intents.list("alice").getFirst().status())
                .isEqualTo(StandingIntent.Status.DONE);
    }

    @Test
    @DisplayName("过期就不参与匹配（票 02）")
    void intentExpiresAtDeadline() {
        StandingIntents intents = new JdbcStandingIntents(jdbc, "claw4j_session");
        Instant now = Instant.now();
        intents.create(new StandingIntents.New("alice", "已经过期了", "客户数", null, null, "alice",
                now.minusSeconds(1), 3, 0, "s-1"));

        assertThat(intents.eligible("alice", "http", "alice", now, 256, null))
                .as("expires_at 在过去的行不该被捞出来")
                .isEmpty();
    }

    @Test
    @DisplayName("清扫与冷却共用一个索引：lifecycle 上要带 last_fired_at")
    void lifecycleIndexCoversLastFiredAt() {
        assertThat(indexColumns("standing_intents_lifecycle"))
                .as("候选查询与 fire 的 where 都带 last_fired_at + cooldown，缺列只能回表")
                .containsExactly("status", "expires_at", "last_fired_at");
    }

    @Test
    @DisplayName("候选查询的索引首列是 owner，且带着 status")
    void scopeIndexLeadsWithOwnerAndCoversStatus() {
        assertThat(indexColumns("standing_intents_scope"))
                .as("一个库多租户，owner 必须在首列；status 是查询的第一道过滤")
                .containsExactly("owner", "status", "channel_scope", "sender_scope");
    }

    @Test
    @DisplayName("触发词上有全文索引：英文原话靠它召回候选")
    void triggerKeywordsCarryAFullTextIndex() {
        assertThat(jdbc.queryForObject(
                "select count(*) from pg_indexes where schemaname = 'claw4j_session'"
                        + " and tablename = 'standing_intents' and indexdef like '%to_tsvector%'",
                Integer.class))
                .as("没有它，全文召回只能全表扫")
                .isEqualTo(1);
    }

    @Test
    @DisplayName("英文原话按任一实词召回：OR 而不是 AND")
    void fullTextQueryRecallsByAnyWord() {
        StandingIntents intents = new JdbcStandingIntents(jdbc, "claw4j_session");
        Instant now = Instant.now();
        intents.create(new StandingIntents.New("alice", "问退款", "refund", null, null, "alice",
                now.plus(Duration.ofDays(90)), 3, 86_400, "s-1"));
        intents.create(new StandingIntents.New("alice", "问客户数", "customer", null, null, "alice",
                now.plus(Duration.ofDays(90)), 3, 86_400, "s-2"));

        assertThat(intents.eligible("alice", "http", "alice", now, 256, "customer | count"))
                .as("AND 语义会让这句一条都召回不到")
                .extracting(StandingIntent::triggerKeywords)
                .containsExactly("customer");
    }

    /**
     * 一个索引上的列，按索引里的顺序。
     *
     * @param indexName 索引名
     * @return 列名
     */
    private List<String> indexColumns(String indexName) {
        return jdbc.queryForList("""
                select a.attname
                  from pg_index i
                  join pg_class c on c.oid = i.indexrelid
                  join unnest(i.indkey) with ordinality as k(attnum, ord) on true
                  join pg_attribute a on a.attrelid = i.indrelid and a.attnum = k.attnum
                 where c.relname = ?
                 order by k.ord
                """, String.class, indexName);
    }

    @Test
    @DisplayName("trigger_embedding 建了但恒为 null：本票只做关键词匹配（ADR-0036）")
    void triggerEmbeddingStaysNull() {
        StandingIntents intents = new JdbcStandingIntents(jdbc, "claw4j_session");
        Instant now = Instant.now();
        intents.create(new StandingIntents.New("alice", "确认口径", "客户数", null, null, "alice",
                now.plus(Duration.ofDays(90)), 3, 86_400, "s-1"));

        assertThat(jdbc.queryForObject(
                "select count(*) from claw4j_session.standing_intents"
                        + " where trigger_embedding is not null", Integer.class))
                .as("写了 embedding 就等于多一次模型调用与一份延迟，这一票明确不做")
                .isZero();
    }
}
