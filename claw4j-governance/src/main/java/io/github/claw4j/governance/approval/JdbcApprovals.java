package io.github.claw4j.governance.approval;

import io.github.claw4j.text.PiiRedactor;
import io.github.claw4j.domain.SessionKeyFormat;
import io.github.claw4j.exec.ExecProperties;
import io.github.claw4j.domain.ApprovalChoice;
import io.github.claw4j.domain.ApprovalVerdict;
import io.github.claw4j.domain.ApproverRoster;
import io.github.claw4j.domain.NotifyPolicy;
import io.github.claw4j.domain.principal.Principal;
import io.github.claw4j.domain.port.AgentPort;
import io.github.claw4j.domain.port.ApprovalCards;
import io.github.claw4j.domain.port.Approvals;
import io.github.claw4j.domain.port.InboundMessage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 审批的唯一实现：请求落在 {@code claw4j_run.approval_request}，裁决落终态并回那段对话，
 * 记录（一次性兑现、过期判定）也在这一处。
 *
 * <p>三个概念共享同一张表和同一个"还挂着且没过期"的判据，所以放在一处：登记、裁决、兑现
 * 对同一行的先后顺序是这一块的全部要点。"推卡片"是 {@link #ask} 的最后一步，失败只记日志
 * ——登记成了就算成了。
 *
 * <p>顺序上的两条硬约束：
 *
 * <ul>
 *   <li><b>资格先判，结论后落</b>：不在名单里的人、以及提出这条请求的人，都不落结论——那条请求
 *       仍然挂着等别人。先落 update 再撤回来要多写一条语句。</li>
 *   <li><b>先落结论，再开新一轮</b>：新一轮里工具会问"有没有一条有效批准"，读的正是这次
 *       update。反过来模型会在一个还没有批准的世界里重发同一个调用，立刻又被拦一次。</li>
 * </ul>
 *
 * <p>一次结论只能落一次：判定与写入是一条语句（{@code where status = 'pending'}），并且带
 * {@code expires_at > now()}——两个审批人同时点，第二个拿到 {@link ApprovalVerdict#ALREADY_DECIDED}。
 */
public class JdbcApprovals implements Approvals {

    private static final Logger log = LoggerFactory.getLogger(JdbcApprovals.class);

    /** 摘要的长度上限，与 {@code args_summary varchar(512)} 对齐；先脱敏再截断，顺序不能反。 */
    private static final int SUMMARY_LIMIT = 480;

    /**
     * 落结论，只在「还挂着、还没过期」的那一行上落得下来。
     *
     * <p>{@code expires_at > now()} 放进 where 而不是先查后判：先查后判留下一个窗口——查的时候
     * 还在有效期内，写的时候已经过了，那个窗口里落下的 allowed 是一条"批得太晚但还是生效了"的记录。
     */
    private static final String CLAIM_SQL =
            "update claw4j_run.approval_request set status = ?, decision = ?,"
                    + " terminal_reason = 'user', resolved_at = now(), resolver_kind = ?,"
                    + " resolver_id = ?, reason = ?"
                    + " where id = ? and status = 'pending' and expires_at > now()";

    /**
     * 批准并当场消费：一条语句把「允许」和「用掉」写在一起（ADR-0053 裁决 2）。
     *
     * <p>分成两步会留下一个「批了、还没人兑」的窗口，而那个窗口正是「模型得原样重发才执行」的来源。
     * 现在批准之后由框架照着冻结件自己跑，不存在第二个环节，所以这两件事就该是同一刻。
     *
     * <p>{@code consumed_by} 记的是<b>批准人</b>：这个模型里「用掉」这个动作就是批准本身。
     * 列注释已按这个口径改过（{@code V1__schema.sql} 里 {@code consumed_by} 的列注释），
     * 不再写成「谁兑现的」——那个人不存在，读库的人会一直去找。
     */
    private static final String CLAIM_ALLOWED_SQL =
            "update claw4j_run.approval_request set status = ?, decision = ?,"
                    + " terminal_reason = 'user', resolved_at = now(), resolver_kind = ?,"
                    + " resolver_id = ?, reason = ?, consumed_at = now(), consumed_by = ?"
                    + " where id = ? and status = 'pending' and expires_at > now()";

    /** 把「还挂着但已经过点」的行落成终态：只靠 expires_at 答不了"这条最后怎么了"。 */
    private static final String EXPIRE_SQL =
            "update claw4j_run.approval_request"
                    + " set status = 'expired', decision = 'deny', terminal_reason = 'timeout',"
                    + " resolved_at = now(), resolver_kind = 'system'"
                    + " where status = 'pending' and expires_at <= now()";

    /** 用户点了一张已经过期的卡片时用：不等到清扫那一分钟。 */
    private static final String EXPIRE_ONE_SQL =
            "update claw4j_run.approval_request"
                    + " set status = 'expired', decision = 'deny', terminal_reason = 'timeout',"
                    + " resolved_at = now(), resolver_kind = 'system'"
                    + " where id = ? and status = 'pending' and expires_at <= now()";

    /** 结论是人在卡片上点的：OpenClaw 四档（device / channel / runtime / system）里我们只有这一档。 */
    private static final String RESOLVER_KIND_CHANNEL = "channel";

    /** 资格判定要 owner，落不下去时要状态与过期与否，批准时要拿来处。一次读全。 */
    private static final String ROW_SQL =
            "select status, expires_at <= now() as expired, execution_id, owner, tool_name,"
                    + " session_key, channel, chat_ref, principal_snapshot, frozen_plan"
                    + " from claw4j_run.approval_request where id = ?";

    /**
     * 登记一条待批请求。
     *
     * <p>过期点用 {@code now() + 毫秒} 算，不传 JVM 算好的绝对时刻：判定那一侧用的是库的时钟。
     * 冻结件与请求一起落——批准的对象是那一条命令，执行前要拿它与现在要跑的逐字符比。
     */
    private static final String ASK_SQL =
            "insert into claw4j_run.approval_request"
                    + " (id, execution_id, owner, tool_name, args_digest, args_summary, status,"
                    + " session_key, channel, chat_ref, principal_snapshot, frozen_plan,"
                    + " requested_at, expires_at)"
                    + " values (?, ?, ?, ?, ?, ?, 'pending', ?, ?, ?, ?, ?::jsonb, now(),"
                    + " now() + (? * interval '1 millisecond'))";

    private static final String PENDING_SQL =
            "select id, execution_id, owner, tool_name, args_summary, status, frozen_plan,"
                    + " expires_at <= now() as expired, expires_at"
                    + " from claw4j_run.approval_request where id = ?";

    /**
     * 列还挂着的请求。
     *
     * <p>三个过滤条件写成 {@code 列 = coalesce(?::text, 列)}：参数不填时比较恒真，填了就按它收窄。
     * 这样只有一条语句，不用按条件拼 where——拼 where 的地方总有一处漏了空格或漏了一个
     * {@code and}，而症状是"过滤没生效"，不报错。代价是这几个条件走不了
     * {@code ix_approval_request_due}，但待批表本来就靠清扫保持在很小的规模。
     *
     * <p>判据与 {@link #PENDING_SQL} 不同：那里按编号读，过期了也要读出来（调用方要看"它过期了"）；
     * 这里是"还挂着的"，所以直接排掉 {@code expires_at <= now()} 的行——清单里列出一条已经
     * 批不了的请求，等于让值班的人白点一次，然后拿到 409。
     */
    private static final String LIST_PENDING_SQL =
            "select id, execution_id, owner, tool_name, args_summary, status, frozen_plan,"
                    + " expires_at <= now() as expired, expires_at"
                    + " from claw4j_run.approval_request"
                    + " where status = 'pending' and expires_at > now()"
                    + " and owner = coalesce(?::text, owner)"
                    + " and chat_ref = coalesce(?::text, chat_ref)"
                    + " and session_key = coalesce(?::text, session_key)"
                    + " order by requested_at desc limit ?";

    /**
     * 按保留期删。
     *
     * <p>用 {@code requested_at} 而不是 {@code resolved_at}：一条永远没人批的请求也该到期消失，
     * 而它的 {@code resolved_at} 是空的。
     */
    private static final String PURGE_AGE =
            "delete from claw4j_run.approval_request"
                    + " where requested_at < now() - (? * interval '1 millisecond')";

    /**
     * 按行数上限删最旧的。
     *
     * <p><b>不能照抄审计那条</b>：审计用 {@code seq}（bigserial 主键），这张表的主键是 {@code id}
     * varchar，没有 seq 列。这里按 {@code (requested_at, id)} 定位——同一毫秒登记的两条靠 id 定序，
     * 否则"删掉比第 N 新更旧的"在并列时不稳定。
     *
     * <p>写成行值比较而不是 {@code not in (select … limit N)}：后者在大表上要物化十万个 id，
     * 而这里只取一个定位点。行数不足时子查询返回空，整个比较为 null，一条都不删。
     *
     * <p>比较是 {@code <=} 不是 {@code <}：子查询 {@code offset N limit 1} 取到的是<b>边界那条</b>
     * （第 N+1 新），它自己也要删。写成 {@code <} 会只删第 N+2 条起，于是每次清理都删不掉东西，
     * 而症状是"上限没生效"，不报错。
     */
    private static final String PURGE_OVER_LIMIT =
            "delete from claw4j_run.approval_request"
                    + " where (requested_at, id) <= ("
                    + "select requested_at, id from claw4j_run.approval_request"
                    + " order by requested_at desc, id desc offset ? limit 1)";

    private static final ObjectMapper MAPPER = JsonMapper.builder().build();

    private final JdbcTemplate jdbc;

    /** 谁有权批（P03）。名单为空时谁都批不了——装配时在构造里喊一次。 */
    private final ApproverRoster roster;

    /** 批准之后在那段对话里开新一轮。可以为 null：只装配了审批表的部署里，批准照样落得下来。 */
    private final AgentPort agent;

    /** {@code allow-always} 的落点。可以为 null：没装 exec 的部署里选不了那一档。 */
    private final JdbcExecAllowlist allowlist;

    /** exec 配置，只用来判"接不接受以后都放行"。可以为 null。 */
    private final ExecProperties exec;

    /** 各通道的卡片能力。空表示这个部署没有卡片，编号与 HTTP 接口照旧能用。 */
    private final List<ApprovalCards> cards;

    /** 一条请求等多久。 */
    private final long ttlMillis;

    /** 审批行留多久（ADR-0069）。取毫秒是为了直接进 SQL 的参数。 */
    private final long retentionMillis;

    /** 保留期的原值，只用于日志。 */
    private final Duration retention;

    /** 行数上限。 */
    private final int maxRows;

    /** 登记计数，用来决定什么时候清一次。 */
    private final AtomicInteger writes = new AtomicInteger();

    /**
     * 每登记这么多条清一次。
     *
     * <p>取 500 与 {@code AuditLedger} 同一口径：够小以至于上限看起来是硬的，又够大以至于清理不是
     * 热路径。上限仍然成立——最多多留这么多行，不影响任何查询的答案。
     */
    static final int PRUNE_EVERY = 500;

    /**
     * 保留期与行数上限的默认值。配置类与这里共用同一对常量，免得"配置说 30 天、代码按 7 天清"。
     */
    public static final Duration DEFAULT_RETENTION = Duration.ofDays(30);

    /** 行数上限的默认值，与 {@code AuditLedger.MAX_ROWS} 同量级。 */
    public static final int DEFAULT_MAX_ROWS = 100_000;

    /** 批准之后替模型执行那一趟（ADR-0053 裁决 2）。必填：没有它，批准之后什么都不会跑。 */
    private final ApprovedPlanRunner runner;

    /**
     * 执行用的线程池。虚拟线程：执行是 I/O（起进程、调 MCP），不占平台线程；
     * 每任务一条，不排队，一个慢命令不会挡住别人。
     */
    private final Executor executor = Executors.newVirtualThreadPerTaskExecutor();

    /** 库读不出来的日志只打一次：每次工具调用都会走到这里。 */
    private volatile boolean degraded;

    /**
     * @param jdbc 主连接池，必填
     * @param roster 审批人名单，必填
     * @param agent 批准之后续跑用的门，可为 null
     * @param allowlist 持久放行的落点，可为 null
     * @param exec exec 配置，可为 null
     * @param cards 卡片能力，可为 null
     * @param ttlMillis 一条请求等多久，毫秒
     * @param retention 审批行留多久，必须为正
     * @param maxRows 审批行最多留几行，必须为正
     * @param runner 批准之后替模型执行的那一趟，必填
     */
    public JdbcApprovals(JdbcTemplate jdbc, ApproverRoster roster, AgentPort agent,
                         JdbcExecAllowlist allowlist, ExecProperties exec,
                         List<ApprovalCards> cards, long ttlMillis, Duration retention, int maxRows,
                         ApprovedPlanRunner runner) {
        this.jdbc = Objects.requireNonNull(jdbc, "jdbc");
        this.roster = Objects.requireNonNull(roster, "roster");
        this.agent = agent;
        this.allowlist = allowlist;
        this.exec = exec;
        this.cards = cards == null ? List.of() : List.copyOf(cards);
        this.ttlMillis = ttlMillis;
        // 这两个是构造参数不是配置：配置在 ApprovalProperties 里校验过，这里只挡住直接 new 的误用。
        // retention 配 0 的后果不是"永远不清"，是每次清理删光全表（含正在等的那条）。
        if (retention == null || retention.isZero() || retention.isNegative()) {
            throw new IllegalArgumentException("retention 必须为正，收到 " + retention);
        }
        if (maxRows <= 0) {
            throw new IllegalArgumentException("maxRows 必须为正，收到 " + maxRows);
        }
        this.retention = retention;
        this.retentionMillis = retention.toMillis();
        this.maxRows = maxRows;
        this.runner = Objects.requireNonNull(runner, "runner");
    }

    /**
     * 登记一条请求，然后试着把卡片推出去。
     *
     * <p>推不出去不影响这一轮：登记成了、编号也回给调用方了，缺的只是"更方便的那个按钮"。
     *
     * @param ask 待批请求
     * @return 审批编号；记不下来时为 empty（调用方仍然要拦下这次调用）
     */
    @Override
    public Optional<String> ask(Ask ask) {
        if (ask == null || blank(ask.owner()) || blank(ask.toolName()) || blank(ask.argsDigest())) {
            return Optional.empty();
        }
        String id = UUID.randomUUID().toString();
        Origin origin = ask.origin();
        try {
            jdbc.update(ASK_SQL, id, ask.executionId(), ask.owner(), ask.toolName(), ask.argsDigest(),
                    summary(ask.argsText()),
                    origin == null ? null : origin.sessionKey(),
                    origin == null ? null : origin.channel(),
                    origin == null ? null : origin.chatRef(),
                    origin == null || origin.principal() == null ? null : encodePrincipal(origin.principal()),
                    ask.frozenPlan(),
                    ttlMillis);
            announce(ask, id);
            pruneIfDue();
            return Optional.of(id);
        }
        catch (RuntimeException failure) {
            warnOnce("登记审批请求失败：这一轮仍然按“没有批准”拦下，但用户拿不到审批编号", failure);
            return Optional.empty();
        }
    }

    /**
     * 落一个审批结论，并把结论投回发起请求的那段对话。
     *
     * <p>顺序固定：读行、判资格、落结论、再叫醒。{@link ApprovalChoice#ALLOW_ALWAYS} 多做一步：
     * 按命令段往 {@code exec_allowlist} 里落条目。落不进去只记日志——结论已经生效，缺的是
     * "下次不用再问"，不是"这次没放行"。
     *
     * @param approvalId 审批编号
     * @param approver 点按钮的人的 {@code userId}
     * @param choice 结论档位
     * @param reason 拒绝理由，可为 null
     * @return 结论与回给操作者的那句话
     */
    @Override
    public Result decide(String approvalId, String approver, ApprovalChoice choice, String reason) {
        if (blank(approvalId)) {
            return new Result(ApprovalVerdict.NOT_FOUND, "没有审批编号，不知道要批哪一条。");
        }
        ApprovalChoice decision = choice == null ? ApprovalChoice.DENY : choice;
        Optional<Row> found = look(approvalId);
        if (found.isEmpty()) {
            return new Result(ApprovalVerdict.NOT_FOUND, "没有这个审批编号。");
        }
        Row row = found.get();
        Optional<ApprovalVerdict> refused = roster.refuse(approver, row.owner());
        if (refused.isPresent()) {
            return new Result(refused.get(), ApprovalNotes.refusalText(refused.get()));
        }
        if (decision == ApprovalChoice.ALLOW_ALWAYS && !allowsAlways(row.frozenPlan())) {
            // 这个请求不接受长期放行（ask=always，或不是 exec 的命令，或这条命令落不进库）。
            // 什么都不改：那条请求仍然挂着，等他选"批准"或"拒绝"。
            return new Result(ApprovalVerdict.NOT_APPLICABLE,
                    "这一条不接受“以后都放行”：当前档位要求每次都由人看一眼，或者它没有可持久的地方。"
                            + "点“批准”只放行这一次。");
        }
        if (claim(approvalId, approver, decision, reason) == 0) {
            // 读的时候还在等，写的时候落不下来：刚好过期 / 已经有结论 / 另一个人刚落完。
            if (expireOne(approvalId)) {
                return new Result(ApprovalVerdict.EXPIRED,
                        "这条审批已经过期了。让提这个请求的人重新发起一次——过期的批准不能补点。");
            }
            return explanationOf(row);
        }
        if (decision == ApprovalChoice.DENY) {
            if (silent(row.sessionKey())) {
                return new Result(ApprovalVerdict.DENIED,
                        ApprovalNotes.deniedText(row.toolName(), reason) + denialTrailer(Reached.SILENT));
            }
            Reached reached = wake(row, ApprovalNotes.deniedNote(row.toolName(), reason));
            return new Result(ApprovalVerdict.DENIED,
                    ApprovalNotes.deniedText(row.toolName(), reason) + denialTrailer(reached));
        }
        int written = decision == ApprovalChoice.ALLOW_ALWAYS ? remember(row) : 0;
        // 框架执行（ADR-0053 裁决 2）：不让模型重发同参数，直接照冻结件跑。
        // 异步：这是 HTTP 入口，一条命令可能跑几分钟，同步执行会把审批接口挂住。
        executor.execute(() -> executeThenWake(approvalId, row, decision, written));
        return new Result(ApprovalVerdict.GRANTED, ApprovalNotes.approvedText(decision, written));
    }

    /**
     * 跑冻结件，然后带着真实结果叫醒原对话。
     *
     * <p>执行走的是同一个工具回调（闸在里面），所以消费、审计里的 {@code approval_id}、
     * 冻结件比对全都复用现成那条路。失败不吞：写进叫醒文案，让对话知道"没成、要再来一次得重新批"。
     *
     * @param row 审批行（冻结件与来处都在里面）
     * @param decision 结论档位
     * @param written 写进放行表的条数（只有 allow-always 会 &gt; 0）
     */
    private void executeThenWake(String approvalId, Row row, ApprovalChoice decision, int written) {
        String note;
        try {
            String result = runner.run(new ApprovedPlanRunner.Approved(approvalId, row.toolName(),
                    row.frozenPlan(), row.owner(), row.sessionKey(), row.channel(), row.chatRef()));
            note = ApprovalNotes.executedNote(row.toolName(), decision, written, result);
        }
        catch (RuntimeException failure) {
            log.warn("批准之后执行失败 tool={} session={}", row.toolName(), row.sessionKey(), failure);
            note = ApprovalNotes.failedNote(row.toolName(), failure);
        }
        wake(row, note);
    }

    /**
     * 读一条请求现在的样子，供审批卡片与接口渲染。
     *
     * <p>{@code expired} 在 SQL 里算：{@code expires_at <= now()} 用的是库的时钟，与写下那一行时
     * 同一个来源。拿 JVM 时钟去比，会在两者有偏差的部署里让卡片显示"还有 3 分钟"而点下去直接失败。
     *
     * @param approvalId 审批编号
     * @return 待批视图；编号为空或读不出来时为 empty
     */
    @Override
    public Optional<Pending> find(String approvalId) {
        if (blank(approvalId)) {
            return Optional.empty();
        }
        try {
            return jdbc.query(PENDING_SQL, this::pendingOf, approvalId).stream().findFirst();
        }
        catch (RuntimeException failure) {
            log.warn("读审批请求失败 approval={}", approvalId, failure);
            return Optional.empty();
        }
    }

    /**
     * 列出还挂着的请求。
     *
     * <p>读失败回空列表而不是抛：调用方（看板、值班脚本）问的是"现在有没有要批的"，
     * 数据库暂时不通时那句回答是"看不到"，不是"没有"——但把异常抛到 HTTP 层会变成 500，
     * 同样是"看不到"。区别在于这里记一条 warn，运维从日志能分辨。
     *
     * @param query 过滤条件，{@code null} 等价于不设条件
     * @return 按发起时间倒序的待批列表
     */
    @Override
    public List<Pending> pending(PendingQuery query) {
        PendingQuery effective = query == null ? PendingQuery.all() : query;
        try {
            return jdbc.query(LIST_PENDING_SQL, this::pendingOf,
                    effective.owner(), effective.chatRef(), effective.sessionKey(), effective.limit());
        }
        catch (RuntimeException failure) {
            log.warn("列待批请求失败 owner={} chatRef={}", effective.owner(), effective.chatRef(), failure);
            return List.of();
        }
    }

    /**
     * 把到点的请求落成 expired。由容器按 {@code claw4j.approval.sweep-interval} 调（默认一分钟）。
     *
     * <p>失败只记 debug：清扫是后台维护，库连不上时下一轮再来。
     *
     * @return 这一轮落成终态的行数
     */
    @Scheduled(fixedDelayString = "${claw4j.approval.sweep-interval:PT1M}")
    public int expireDue() {
        try {
            int expired = jdbc.update(EXPIRE_SQL);
            if (expired > 0) {
                log.info("审批清扫：{} 条超时未处理，已落成 expired", expired);
            }
            return expired;
        }
        catch (RuntimeException failure) {
            log.debug("审批清扫这一轮没跑成", failure);
            return 0;
        }
    }

    /**
     * 把这条请求推给「它自己那段对话」。
     *
     * <p>推给会话而不是名单上的每个人：那需要一张"人 → 会话"的地址表，而飞书那边还得知
     * {@code chat_id}。卡片落回那段对话之后，名单里的人点得动，不在名单里的人点了会被拒。
     *
     * @param ask 刚登记的那条请求
     * @param approvalId 审批编号
     */
    private void announce(Ask ask, String approvalId) {
        if (cards.isEmpty()) {
            return;
        }
        Origin origin = ask.origin();
        if (origin == null || origin.channel() == null || origin.chatRef() == null) {
            return;
        }
        Pending card = new Pending(approvalId, ask.executionId(), ask.owner(), ask.toolName(),
                summary(ask.argsText()), "pending", false, null, ask.allowAlways());
        for (ApprovalCards sender : cards) {
            if (!sender.channel().equals(origin.channel())) {
                continue;
            }
            try {
                sender.announce(origin.chatRef(), card);
            }
            catch (RuntimeException failure) {
                log.warn("审批卡片没发出去：通道 {} 地址 {} 审批 {}",
                        origin.channel(), origin.chatRef(), approvalId, failure);
            }
        }
    }

    /**
     * 这条请求接不接受"以后都放行"。
     *
     * <p>两个条件，对着 OpenClaw 的 {@code resolveExecApprovalAllowedDecisions}：
     * {@code ask=always} 时不接受（含义是每条都要人看）；这一次落不进库时也不接受
     * （给了按钮点下去写零条、却回一句"以后都放行"）。
     *
     * <p>判据不看工具名：只有 exec 会写冻结件，所以"有没有冻结件"就是"它有没有持久放行的落点"。
     * 拿工具名比字符串的话，库那边改一次名字，这里就静默退化成 {@code not_applicable}。
     *
     * @param frozenPlan 那一行冻结的计划，可空
     * @return 接受时为 {@code true}
     */
    private boolean allowsAlways(String frozenPlan) {
        return AgentExecApprovalPort.allowsAlways(exec, FrozenPlanJson.decode(frozenPlan));
    }

    /**
     * 把这一条批准变成一条持久放行，返回真正写下去的条数。
     *
     * <p>从审批行上的冻结件重建，不从内存里的请求对象：结论可能在另一个进程、另一天落的。
     *
     * @param row 审批行
     * @return 写下去的条目数；一段表达不出来、或没有放行表时为 0
     */
    private int remember(Row row) {
        if (allowlist == null) {
            log.warn("选了 allow-always，但这个部署没有装配 exec 的放行表：这一条只生效一次（tool={}）",
                    row.toolName());
            return 0;
        }
        return allowlist.remember(FrozenPlanJson.decode(row.frozenPlan()));
    }

    /**
     * 落结论。
     *
     * @param approvalId 审批编号
     * @param approver 审批人
     * @param choice 结论档位
     * @param reason 拒绝理由，可为 null
     * @return 影响的行数，0 表示那一行已经不是「等着且没过期」了
     */
    private int claim(String approvalId, String approver, ApprovalChoice choice, String reason) {
        try {
            if (choice == ApprovalChoice.DENY) {
                return jdbc.update(CLAIM_SQL, "denied", "deny", RESOLVER_KIND_CHANNEL,
                        approver, reason, approvalId);
            }
            if (choice == ApprovalChoice.ALLOW_ALWAYS) {
                // allow-always 不写兑现时间：表上的 ck_approval_request_consumed 只允许 allow-once 有，
                // 语义也对——它是一条长期通行证（落 exec_allowlist），不是一次用完的凭证。
                return jdbc.update(CLAIM_SQL, "allowed", "allow-always", RESOLVER_KIND_CHANNEL,
                        approver, reason, approvalId);
            }
            // allow-once：允许与消费同一条语句（ADR-0053 裁决 2）——批准之后由框架执行，
            // 没有第二个环节去消费，所以这两件事就是同一刻。
            return jdbc.update(CLAIM_ALLOWED_SQL, "allowed", "allow-once", RESOLVER_KIND_CHANNEL,
                    approver, reason, approver, approvalId);
        }
        catch (RuntimeException failure) {
            log.error("审批结论落不下来 approval={}", approvalId, failure);
            return 0;
        }
    }

    /**
     * 只落这一条到期行。
     *
     * @param approvalId 审批编号
     * @return true 表示它确实是「还挂着且已过期」，刚刚被落成了 expired
     */
    private boolean expireOne(String approvalId) {
        try {
            return jdbc.update(EXPIRE_ONE_SQL, approvalId) > 0;
        }
        catch (RuntimeException failure) {
            log.debug("这条审批没能落成 expired approval={}", approvalId, failure);
            return false;
        }
    }

    /**
     * 回到发起请求的那段对话，开新一轮，把结论交给模型。
     *
     * <p>身份用发起人的快照，不用审批人的（基线）：用审批人的身份跑等于"我批了就能用我的权限干"。
     * 没有来处就不跑——猜一个身份是提权，猜一段对话是回答落到别人那里。
     *
     * @param row 审批行
     * @param note 要交给模型的那句话
     * @return 说到了哪一步
     */
    private Reached wake(Row row, String note) {
        if (agent == null) {
            return Reached.NO_AGENT;
        }
        Optional<Principal> principal = decodePrincipal(row.principalSnapshot());
        if (principal.isEmpty() || blank(row.sessionKey()) || blank(row.chatRef())) {
            return Reached.NO_ORIGIN;
        }
        InboundMessage message = new InboundMessage(
                principal.get(),
                row.chatRef(),
                note,
                Instant.now(),
                null,
                row.channel(),
                NotifyPolicy.DONE_ONLY,
                null,
                row.sessionKey(),
                true);
        try {
            agent.reply(message);
        }
        catch (RuntimeException failure) {
            log.error("审批之后那一轮没跑起来 session={}", row.sessionKey(), failure);
            return Reached.FAILED;
        }
        return Reached.DELIVERED;
    }

    /**
     * 这段会话要不要跳过投递。
     *
     * <p>照 OpenClaw 的 {@code isSubagentSessionKey || isCronSessionKey}，<b>只对拒绝生效</b>：
     * 子 Agent 拿到的拒绝已经是它那一轮的工具结果；定时任务没有人正在读它。批准照常投，
     * 那是"接着做"的入口。
     *
     * @param sessionKey 会话键，可以为 {@code null}
     * @return 跳过投递时为 {@code true}
     */
    private static boolean silent(String sessionKey) {
        return sessionKey != null
                && (sessionKey.contains("subagent:") || sessionKey.contains(SessionKeyFormat.CRON_PREFIX));
    }

    /**
     * 落不下来时，究竟是哪一种落不下来。
     *
     * @param row 审批行
     * @return 结论与解释
     */
    private static Result explanationOf(Row row) {
        if ("expired".equals(row.status()) || ("pending".equals(row.status()) && row.expired())) {
            return new Result(ApprovalVerdict.EXPIRED,
                    "这条审批已经过期了。让提这个请求的人重新发起一次——过期的批准不能补点。");
        }
        if (!"pending".equals(row.status())) {
            return new Result(ApprovalVerdict.ALREADY_DECIDED,
                    "这条审批已经有结论了（" + row.status() + "），再点一次不会改变它。");
        }
        return new Result(ApprovalVerdict.ALREADY_DECIDED, "这条审批刚刚被别人定过结论了。");
    }

    /**
     * 拒掉的尾巴：说清「那段对话知道了」还是「没人可告知」。
     *
     * @param reached 说到了哪一步
     * @return 追加在结论后面的那句
     */
    private static String denialTrailer(Reached reached) {
        return switch (reached) {
            case DELIVERED -> "那段对话已经收到这条结论。";
            case NO_AGENT -> "但这个部署没有 Agent 在跑，那段对话不会被告知。";
            case NO_ORIGIN -> "但这条请求没有留下完整的来处，那段对话不会被告知——"
                    + "让提这个请求的人知道这件事没做。";
            case FAILED -> "结论已经落库，但那段对话没被通知到（见日志）。";
            case SILENT -> "那一段是子 Agent 或定时任务，按约定不把拒绝投回去。";
        };
    }

    /**
     * 读一条请求现在的样子。
     *
     * <p>读不出来按「没有这一条」处理：这一侧是做决定的那一侧，读不到就什么都不能落。
     *
     * @param approvalId 审批编号
     * @return 那一行；读不出来时为 empty
     */
    private Optional<Row> look(String approvalId) {
        List<Row> rows;
        try {
            rows = jdbc.query(ROW_SQL, this::rowOf, approvalId);
        }
        catch (RuntimeException failure) {
            log.warn("审批表读不出来 approval={}", approvalId, failure);
            return Optional.empty();
        }
        return rows.stream().findFirst();
    }

    private Pending pendingOf(ResultSet row, int index) throws SQLException {
        return new Pending(row.getString("id"), row.getString("execution_id"), row.getString("owner"),
                row.getString("tool_name"), row.getString("args_summary"), row.getString("status"),
                row.getBoolean("expired"),
                row.getObject("expires_at", java.time.OffsetDateTime.class).toInstant(),
                allowsAlways(row.getString("frozen_plan")));
    }

    private Row rowOf(ResultSet row, int index) throws SQLException {
        return new Row(row.getString("status"), row.getBoolean("expired"),
                row.getString("owner"), row.getString("tool_name"),
                row.getString("session_key"), row.getString("channel"), row.getString("chat_ref"),
                row.getString("principal_snapshot"), row.getString("frozen_plan"));
    }

    /**
     * 给人看的摘要：先脱敏，再截断。
     *
     * <p>顺序不能反。反过来的话，一个手机号会被截成两半，两半都不再匹配号码规则，于是掩码失效、
     * 前半截原样进库。
     *
     * @param raw 原始文本，可以为 {@code null}
     * @return 摘要；{@code null} 入参返回空串
     */
    private static String summary(String raw) {
        String masked = PiiRedactor.mask(raw == null ? "" : raw);
        // 再剥一层不可见字符（票 07），然后才截断：长度预算要按"看得见的字"算，
        // 否则一段方向控制符能白吃掉摘要的字数，而卡片上看不出少了什么。
        String visible = Visible.of(masked);
        return visible.length() <= SUMMARY_LIMIT ? visible : visible.substring(0, SUMMARY_LIMIT - 1) + "…";
    }

    private static String encodePrincipal(Principal principal) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("userId", principal.userId());
        return node.toString();
    }

    /**
     * 读回一份身份。
     *
     * <p>缺 {@code userId} 就当成读不出来，不补默认值：补出来的身份会让续跑以一个没人授予过的
     * 身份发生。旧记录里多出来的字段直接忽略。
     *
     * @param json 快照 JSON，可以为 {@code null}
     * @return 身份；读不出来时为 empty
     */
    private static Optional<Principal> decodePrincipal(String json) {
        if (blank(json)) {
            return Optional.empty();
        }
        try {
            JsonNode node = MAPPER.readTree(json);
            JsonNode userId = node == null ? null : node.get("userId");
            if (userId == null || userId.isNull() || userId.asText().isBlank()) {
                log.warn("发起人快照缺少 userId，这件事不续跑");
                return Optional.empty();
            }
            return Optional.of(new Principal(userId.asText()));
        }
        catch (Exception broken) {
            log.warn("发起人快照读不出来，这件事不续跑", broken);
            return Optional.empty();
        }
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private void warnOnce(String message, RuntimeException failure) {
        if (!degraded) {
            degraded = true;
            log.warn(message + "（之后同类失败不再逐条打日志）", failure);
        }
    }

    /**
     * 结论再说到了哪一步。四种结果对应四句完全不同的话——把「结论落了」与「说到了」混成一句
     * 「已处理」，点按钮的人会以为那段对话知道，而它可能一无所知。
     */
    private enum Reached {
        /** 真的在那段对话里开了一轮。 */
        DELIVERED,
        /** 这个部署没有 Agent：结论落得下来，没人接着做，也没人可告知。 */
        NO_AGENT,
        /** 请求没留下完整的来处：猜一个地址比不说更糟。 */
        NO_ORIGIN,
        /** 那一轮没跑起来（模型侧报错）。结论已落库，但对话不知道。 */
        FAILED,
        /** 那段会话是子 Agent 或定时任务：按约定不投递拒绝。 */
        SILENT
    }

    /**
     * 审批行。
     *
     * @param sessionKey 这条请求来自哪一段对话（含段）
     * @param channel 卡片与结果的投递通道，可空
     * @param chatRef 通道内的会话地址
     * @param principalSnapshot 发起人的身份快照（JSON），可空
     * @param frozenPlan 批准那一刻冻结的执行计划（JSON），可空；只有 exec 会写
     */
    private record Row(String status, boolean expired, String owner, String toolName,
                       String sessionKey, String channel, String chatRef, String principalSnapshot,
                       String frozenPlan) {
    }

    /** 登记计数到点就清一次。失败不影响这一条登记——{@link #prune()} 自己吃掉异常。 */
    private void pruneIfDue() {
        if (writes.incrementAndGet() % PRUNE_EVERY == 0) {
            prune();
        }
    }

    /**
     * 清一次：先按保留期，再按行数上限（ADR-0069）。
     *
     * <p>与审计同一套调度：每 {@value #PRUNE_EVERY} 次登记一次。这里没有另起定时器——审批的清扫
     * （过期）已经有一分钟的节拍，再挂一个只为了删行的任务，两个节拍以后会被调成不一样。
     *
     * <p>清理失败只是表在长，不该让一次工具调用失败：记 debug，下一轮再说。
     *
     * @return 这一次清掉多少行
     */
    int prune() {
        int expired = 0;
        int overLimit = 0;
        try {
            expired = jdbc.update(PURGE_AGE, retentionMillis);
            overLimit = jdbc.update(PURGE_OVER_LIMIT, maxRows);
        } catch (RuntimeException failure) {
            log.debug("审批表的清理这一轮没跑成", failure);
        }
        if (expired > 0) {
            log.info("审批表按 {} 天保留期清掉 {} 条", retention.toDays(), expired);
        }
        if (overLimit > 0) {
            log.info("审批表超过 {} 行上限，清掉最旧的 {} 条", maxRows, overLimit);
        }
        return expired + overLimit;
    }
}
