package io.github.claw4j.governance.audit;

import io.github.claw4j.domain.audit.MessageOutcome;
import io.github.claw4j.domain.port.AuditQuery;
import io.github.claw4j.domain.port.MessageAudit;
import io.github.claw4j.domain.principal.Principal;
import io.github.claw4j.governance.PostgresDb;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 审计读侧：写进去的东西能不能按各个维度、按游标查回来（ADR-0037 票 03）。
 *
 * <p>为什么不拿假的 {@code JdbcTemplate}：这一层没有业务规则，全部内容就是那条拼出来的 SQL 与映射。
 * 假模板能验的只有「拼了几个条件」，而 {@code limit ?} 少一句、{@code order by seq desc} 写成
 * {@code at desc}、时间窗写成开区间——这些都不会让「传了几个参数」变红。所以起一个真库，
 * 走真写入（{@link ToolCallAudit} / {@link JdbcMessageAudit}）再走真读出。
 */
@DisplayName("审计读侧：过滤、翻页、消息列")
class JdbcAuditQueryTest {

    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>(PostgresDb.IMAGE);

    private static JdbcTemplate jdbc;

    private AuditLedger ledger;

    private ToolCallAudit tools;

    private JdbcMessageAudit messages;

    private AuditQuery query;

    @BeforeAll
    static void startDatabase() {
        POSTGRES.start();
        jdbc = PostgresDb.migrate(POSTGRES);
    }

    @BeforeEach
    void setUp() {
        jdbc.execute("truncate claw4j_run.audit_event");
        ledger = new AuditLedger(jdbc, new SimpleMeterRegistry());
        tools = new ToolCallAudit(ledger::record);
        messages = new JdbcMessageAudit(ledger, new AuditPseudonyms(jdbc), true);
        query = new JdbcAuditQuery(jdbc);
    }

    @Test
    @DisplayName("什么样的都没记：回一个空页，不给游标")
    void emptyTableIsAnEmptyPage() {
        AuditQuery.Page page = query.query(AuditQuery.Filter.page(null, 10));

        assertThat(page.rows()).isEmpty();
        assertThat(page.nextCursor())
                .as("没有下一页，游标就得是空的：给一个非空游标会让前端一直点")
                .isNull();
    }

    @Test
    @DisplayName("一轮的开始与结束、工具的开始与结束：新的在前，类型各是各的")
    void rowsComeBackNewestFirst() {
        AuditEvent.Scope scope = scope();
        tools.runStarted(scope);
        tools.toolStarted(scope, "querySales", "{\"sql\":\"select 1\"}", "call-1");
        tools.toolFinished(scope, "querySales", "{\"sql\":\"select 1\"}", null, "call-1");
        tools.runFinished(scope, AuditStatus.SUCCEEDED, null);

        List<AuditQuery.Row> rows = query.query(AuditQuery.Filter.page(null, 10)).rows();

        assertThat(rows).extracting(AuditQuery.Row::eventType).containsExactly(
                "agent_run", "tool_action", "tool_action", "agent_run");
        assertThat(rows).extracting(AuditQuery.Row::seq)
                .as("按 seq 倒序：同一毫秒里写的几条不能靠时间排")
                .isSortedAccordingTo(java.util.Comparator.reverseOrder());
        assertThat(rows.get(1).toolName()).isEqualTo("querySales");
        assertThat(rows.get(1).toolCallId()).as("调用编号是哈希后落库的").startsWith("sha256:");
        assertThat(rows.get(1).message()).as("工具行没有消息那几列").isNull();
    }

    @Test
    @DisplayName("按执行编号过滤：只回那一轮，别人的一行不混进来")
    void filterByExecution() {
        tools.runStarted(AuditEvent.Scope.of("exec-1", "session-a", new Principal("zhang"), "http"));
        tools.runStarted(AuditEvent.Scope.of("exec-2", "session-b", new Principal("zhang"), "http"));

        assertThat(query.query(new AuditQuery.Filter("exec-1", null, null, null, null, null, null,
                null, null, null, 10)).rows())
                .extracting(AuditQuery.Row::executionId).containsExactly("exec-1");
    }

    @Test
    @DisplayName("按 kind + status 过滤：被拦下的那条才出来")
    void filterByKindAndStatus() {
        AuditEvent.Scope scope = scope();
        tools.toolFinished(scope, "querySales", "{\"sql\":\"select 1\"}", null, "call-1");
        tools.rejected(scope, "Bash", "{\"command\":\"rm -rf /\"}", "call-2");

        List<AuditQuery.Row> blocked = query.query(new AuditQuery.Filter(null, null, null,
                "tool_action", null, "blocked", null, null, null, null, 10)).rows();

        assertThat(blocked).singleElement().satisfies(row -> {
            assertThat(row.toolName()).isEqualTo("Bash");
            assertThat(row.status()).isEqualTo("blocked");
            assertThat(row.errorCode()).isEqualTo("tool_blocked");
        });
    }

    @Test
    @DisplayName("翻页用 seq 游标：两页不重不漏，最后一页没有游标")
    void pagingUsesTheSeqCursor() {
        AuditEvent.Scope scope = scope();
        for (int i = 1; i <= 4; i++) {
            tools.toolStarted(scope, "tool-" + i, "{}", "call-" + i);
        }

        AuditQuery.Page first = query.query(AuditQuery.Filter.page(null, 2));
        assertThat(first.rows()).hasSize(2);
        assertThat(first.nextCursor()).as("还有下一页").isNotNull();

        AuditQuery.Page second = query.query(AuditQuery.Filter.page(first.nextCursor(), 2));
        assertThat(second.rows()).hasSize(2);
        assertThat(second.nextCursor()).as("取完了，别再给游标").isNull();

        assertThat(List.of(first.rows().get(0).seq(), first.rows().get(1).seq(),
                second.rows().get(0).seq(), second.rows().get(1).seq()))
                .as("两页拼起来正好是全部四条，没有重复也没有漏")
                .doesNotHaveDuplicates()
                .hasSize(4);
    }

    @Test
    @DisplayName("消息行带自己的那一组列，按通道能查；工具行这两格是空的")
    void messageRowsCarryTheirOwnColumns() {
        messages.inbound(new MessageAudit.Inbound("exec-1", "ops", "feishu", "chat-1", "om-1",
                "u-7", MessageOutcome.COMPLETED, null, 42, true));
        messages.outbound(new MessageAudit.Outbound("exec-1", "ops", "feishu", "chat-1", "om-1",
                MessageOutcome.COMPLETED, null, null, "text", 17, true));
        tools.toolStarted(scope(), "querySales", "{}", "call-1");

        List<AuditQuery.Row> byChannel = query.query(new AuditQuery.Filter(null, null, null,
                "message", null, null, "feishu", null, null, null, 10)).rows();

        assertThat(byChannel).hasSize(2);
        assertThat(byChannel).extracting(AuditQuery.Row::eventType)
                .containsExactlyInAnyOrder("inbound_message", "outbound_message");
        assertThat(byChannel).allSatisfy(row -> {
            assertThat(row.message()).as("消息行一定有这一组").isNotNull();
            assertThat(row.message().durationMs()).isPositive();
            assertThat(row.channel()).isEqualTo("feishu");
            assertThat(row.message().conversationRef())
                    .as("对话地址是假名，原文不进库").startsWith("hmac-sha256:v1:");
        });

        AuditQuery.Row inbound = byChannel.stream()
                .filter(row -> "inbound_message".equals(row.eventType()))
                .findFirst().orElseThrow();
        assertThat(inbound.actorType()).as("入站的执行者是发消息的人").isEqualTo("channel_sender");
        assertThat(inbound.actor()).as("发送者身份只以假名落库").startsWith("hmac-sha256:v1:");
        assertThat(inbound.message().messageRef()).startsWith("hmac-sha256:v1:");
        assertThat(inbound.message().deliveryKind())
                .as("入站没有交付形态——那是出站才有的格").isNull();
    }

    @Test
    @DisplayName("时间窗是闭区间，换算在库里做")
    void timeWindowIsInclusive() {
        tools.runStarted(scope());
        long at = query.query(AuditQuery.Filter.page(null, 10)).rows().getFirst().at().toEpochMilli();

        assertThat(query.query(new AuditQuery.Filter(null, null, null, null, null, null, null,
                at - 1_000, at + 1_000, null, 10)).rows())
                .as("两端都含：同一条不该因为差一毫秒被排除").hasSize(1);
        assertThat(query.query(new AuditQuery.Filter(null, null, null, null, null, null, null,
                at + 1, null, null, 10)).rows())
                .as("窗从它之后开始，就没有它了").isEmpty();
        assertThat(query.query(new AuditQuery.Filter(null, null, null, null, null, null, null,
                null, at - 1, null, 10)).rows())
                .as("窗到它之前结束，也没有它").isEmpty();
    }

    @Test
    @DisplayName("不给过滤条件：走默认条数，不报错")
    void nullFilterFallsBackToTheDefault() {
        tools.runStarted(scope());

        assertThat(query.query(null).rows()).hasSize(1);
    }

    private static AuditEvent.Scope scope() {
        return AuditEvent.Scope.of("exec-1", "session-a", new Principal("zhang"), "http");
    }
}
