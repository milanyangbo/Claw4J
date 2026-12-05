package io.github.claw4j.governance.approval;

import jakarta.annotation.PostConstruct;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * 审批的两条策略（P02、P03）：等多久、谁能批。
 *
 * <p>过期点是策略，写在代码与配置里，不写在表上：表上放一个 {@code default now() + 10min} 会让
 * 「改了配置但库里还是十分钟」这种偏差看不见。写进配置、由应用算，改一处就真的改了一处
 * （{@code V1__schema.sql} 里 {@code expires_at} 那条列注释）。
 *
 * <p>十分钟是「够一个人看见并点一下」的量：太短则审批人开会回来时卡片已经作废，人会开始要求刷新而
 * 不是点按钮；太长则一条被忘掉的请求三天后还能放行，而三天前的上下文早不是现在要干的事。真需要跨时区
 * 审批时把它调大，但那是刻意的决定，不是默认。
 *
 * <p>审批人名单（P03）与业务角色是两张表：这里写的是「谁愿意为别人的操作负责」，
 * {@code claw4j.channel.http.roles} 写的是「谁能读哪些表」。挂到角色上的话，任何一次提权
 * （给某人加 {@code admin}）都会静默扩大审批面。
 *
 * <p>默认空等于没人能批，方向与"没有审批设施就没人能批"一致：忘配置时卡住，不是谁都能点
 * 头。代价是忘配置时所有待批请求都会过期，所以装配时会在日志里说一声（见
 * {@code JdbcApprovals} 的构造函数）。
 */
@ConfigurationProperties(prefix = "claw4j.approval")
public class ApprovalProperties {

    /** 一条请求等多长。默认十分钟。 */
    private Duration ttl = Duration.ofMinutes(10);

    /**
     * 能批的人（{@code Principal#userId()}）。飞书那一侧写 {@code open_id}，HTTP 那一侧写用户名。
     *
     * <p>写 role 名是无效的：名单按人比，不按角色比——理由见类注释。
     */
    private List<String> approvers = new ArrayList<>();

    /**
     * 哪些工具要先经人批准（{@code Principal#userId()} 之外的维度：按工具名）。
     *
     * <p>默认空：随包发出的工具一个都不声明"要审批"。exec 不走这一条——它按
     * {@code security × ask} 在执行那一刻算，一条命令一判，按工具名一刀切表达不了
     * "白名单命中就放行"。MCP 工具或插件要人批时写在这里。
     */
    private List<String> requiredTools = new ArrayList<>();

    /** 过期清扫多久跑一次。默认一分钟；写 0 会变成热循环，所以非法值由调度器自己拒绝。 */
    private Duration sweepInterval = Duration.ofMinutes(1);

    /**
     * 审批行留多久。默认 30 天，与 {@code AuditLedger} 同一口径。
     *
     * <p>这张表存的是 {@code frozen_plan} 与 {@code principal_snapshot}——被批准的那份参数与当时的
     * 身份快照。不清理它就是一份没人管的参数档案（ADR-0069）。
     */
    private Duration retention = JdbcApprovals.DEFAULT_RETENTION;

    /** 行数上限。默认 10 万，与审计同一口径。 */
    private int maxRows = JdbcApprovals.DEFAULT_MAX_ROWS;

    /**
     * 一条请求等多长，默认十分钟。
     *
     * @return 有效期
     */
    public Duration getTtl() {
        return ttl;
    }

    /**
     * 设置有效期。过期边界由应用写入 {@code expires_at}，不依赖表上的默认值。
     *
     * @param ttl 有效期
     */
    public void setTtl(Duration ttl) {
        this.ttl = ttl;
    }

    /**
     * 能批的人。
     *
     * @return 审批人名单
     */
    public List<String> getApprovers() {
        return approvers;
    }

    /**
     * 设置审批人名单。传 null 等于清空。
     *
     * @param approvers 审批人名单
     */
    public void setApprovers(List<String> approvers) {
        this.approvers = approvers == null ? new ArrayList<>() : new ArrayList<>(approvers);
    }

    /**
     * 哪些工具要先经人批准。
     *
     * @return 工具名清单
     */
    public List<String> getRequiredTools() {
        return requiredTools;
    }

    /**
     * 设置要审批的工具名。传 null 等于清空。
     *
     * @param requiredTools 工具名清单
     */
    public void setRequiredTools(List<String> requiredTools) {
        this.requiredTools = requiredTools == null ? new ArrayList<>() : new ArrayList<>(requiredTools);
    }

    /**
     * 启动期自洽校验（ADR-0066 票 01）：有人要用审批，就必须有人能批。
     *
     * <p>判据取窄，只看「{@code required-tools} 非空而 {@code approvers} 为空」：那种部署里每个标了
     * 审批的工具都会挂到 {@code ttl} 过期，再按「没批」拒——用不了，而且日志里只有一条 WARN。
     * 默认部署（没人要用审批）照常启动。
     *
     * @throws IllegalStateException 有人要用审批而没人能批
     */
    @PostConstruct
    public void validate() {
        if (retention == null || retention.isZero() || retention.isNegative()) {
            throw new IllegalStateException(
                    "claw4j.approval.retention 是 " + retention + "：留存期必须为正。"
                            + "0 或负数不是「永远不清」，是让每次清理都变成一条删全表的语句——"
                            + "这张表存的是冻结参数与身份快照，没有理由永远留着。");
        }
        if (maxRows <= 0) {
            throw new IllegalStateException(
                    "claw4j.approval.max-rows 是 " + maxRows + "：行数上限必须为正。"
                            + "写 0 等于每次清理删光所有审批行，正在等的那条也会被删掉。");
        }
        if (requiredTools.isEmpty() || !approvers.isEmpty()) {
            return;
        }
        throw new IllegalStateException("claw4j.approval.required-tools 里写的是 " + requiredTools
                + "，要求这些工具执行前先经人批准；而 claw4j.approval.approvers 一个人都没有，"
                + "没有人能点这个头——每一条申请都会挂到 " + ttl.toMinutes() + " 分钟后过期再被拒。"
                + "二选一：把审批人填进去（飞书填 open_id，HTTP 填用户名），"
                + "或把 required-tools 清空（不要审批）。");
    }

    /**
     * 审批行留多久。
     *
     * @return 留存期
     */
    public Duration getRetention() {
        return retention;
    }

    /**
     * 设置留存期。
     *
     * @param retention 留存期，必须为正
     */
    public void setRetention(Duration retention) {
        this.retention = retention;
    }

    /**
     * 行数上限。
     *
     * @return 最多留几行
     */
    public int getMaxRows() {
        return maxRows;
    }

    /**
     * 设置行数上限。
     *
     * @param maxRows 最多留几行，必须为正
     */
    public void setMaxRows(int maxRows) {
        this.maxRows = maxRows;
    }

    /**
     * 过期清扫间隔。
     *
     * @return 间隔
     */
    public Duration getSweepInterval() {
        return sweepInterval;
    }

    /**
     * 设置过期清扫间隔。
     *
     * @param sweepInterval 间隔
     */
    public void setSweepInterval(Duration sweepInterval) {
        this.sweepInterval = sweepInterval == null ? Duration.ofMinutes(1) : sweepInterval;
    }
}
