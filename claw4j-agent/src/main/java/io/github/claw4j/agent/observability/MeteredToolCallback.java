package io.github.claw4j.agent.observability;

import io.github.claw4j.governance.audit.AuditEvent;
import io.github.claw4j.governance.audit.ToolCallAudit;
import io.github.claw4j.governance.audit.ToolCallScopes;
import io.github.claw4j.domain.ContextKeys;
import io.github.claw4j.exec.ApprovalPendingStop;
import io.github.claw4j.observability.LlmContentObservationHandler;
import io.github.claw4j.tool.failure.ToolFailure;
import io.github.claw4j.tool.failure.ToolFailureCode;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.ai.tool.observation.ToolCallingObservationContext;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * 给一个工具加计量、一段 span 与两条审计事件。
 *
 * <p>包在 {@code ToolCallback} 上而不是 {@code ToolCallingManager}：一次 {@code executeToolCalls} 可能执行
 * 零个、一个或多个调用，计在 manager 上数的是轮次，而「哪个工具被问得多」只有按工具算才有用。
 *
 * <p>扣额度不在这里：额度是目标上的 token 预算，按轮记账，「这一轮绕了太多次」的止损由工具循环执行。
 *
 * <p>这里看不到 {@code denied}：被拦下的调用根本没被执行。两个 {@code call} 重载都要覆写——带
 * {@code ToolContext} 的那个是 default 方法，但它未必转调单参那个。
 */
public class MeteredToolCallback implements ToolCallback {

    public static final String TOOL_CALLS = "claw4j.tool.calls";

    /** span 上的工具名。与 {@code claw4j.tool.calls} 的 {@code tool} 标签同一个口径。 */
    public static final String ATTR_TOOL = "claw4j.tool";

    private final ToolCallback delegate;
    private final String toolName;
    private final MeterRegistry registry;

        /** 审计（P07）。可以为 null：没有 run 存储时就没有可写的落点。 */
    private final ToolCallAudit audit;

        /** 观测注册表，只用来读「当前这次调用是哪个 {@code toolCallId}」。 */
    private final ObservationRegistry observations;

    /**
     * 只加计量的包装。
     *
     * @param registry 指标注册表；为 null 表示调用方没装 actuator，照常记录调用，只是没有指标可报
     */
    public MeteredToolCallback(ToolCallback delegate, MeterRegistry registry) {
        this(delegate, registry, null, ObservationRegistry.NOOP);
    }

    /**
     * 加上审计的包装。
     *
     * @param registry 指标注册表，可为 null
     * @param audit 为 null 表示没装配审计：计量照常，只是这一次调用不会留下一行审计
     */
    public MeteredToolCallback(ToolCallback delegate, MeterRegistry registry, ToolCallAudit audit) {
        this(delegate, registry, audit, ObservationRegistry.NOOP);
    }

    /**
     * 完整包装，并且能读到工具调用编号。
     *
     * @param registry 指标注册表，可为 null
     * @param audit 审计接缝，可为 null
     * @param observations 框架那个观测注册表；为 null 按
     *     {@link ObservationRegistry#NOOP} 处理——少传一个参数不该让调用失败，只是拿不到编号
     */
    public MeteredToolCallback(ToolCallback delegate, MeterRegistry registry,
                               ToolCallAudit audit, ObservationRegistry observations) {
        this.delegate = Objects.requireNonNull(delegate, "delegate");
        this.registry = registry;
        this.audit = audit;
        this.observations = observations == null ? ObservationRegistry.NOOP : observations;
        this.toolName = delegate.getToolDefinition().name();
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return delegate.getToolDefinition();
    }

    @Override
    public ToolMetadata getToolMetadata() {
        return delegate.getToolMetadata();
    }

    /**
     * 单参重载：这一层拿不到 {@code executionId}，于是不会有审计行。计量照记——它记的是这个工具被调了
     * 多少次、成没成，与有没有 run 无关。
     * @return 工具的返回内容
     */
    @Override
    public String call(String toolInput) {
        try {
            String result = delegate.call(toolInput);
            count("ok");
            return result;
        }
        catch (RuntimeException failure) {
            if (failure instanceof ApprovalPendingStop) {
                // 与带上下文那一路同口径：挂起等批不算错误，理由见 awaitingApproval
                count("blocked", ToolFailureCode.BLOCKED.code());
                throw failure;
            }
            markFailure(failure);
            count("error", ToolFailure.of(failure).code().code());
            throw failure;
        }
    }

    /**
     * 带上下文的那一个重载：{@code executionId} 与审计的 scope 只在它这里拿得到。
     *
     * <p>span 上不挂审计行号：审计与 trace 是两条独立的管道，共同的键是 {@code claw4j.execution.id}——拿它去
     * 库里查，一次运行的每条事件都在。挂一个「第几行」既不比它多回答什么，又把两条本可以各自演进的管道钉在一起。
     *
     * @param toolContext 工具上下文，{@code executionId} 与身份从这里取
     * @return 工具的返回内容
     */
    @Override
    public String call(String toolInput, ToolContext toolContext) {
        // 编号要在开始那条审计之前读：它把「这次调用」与库里的两行审计串起来。
        String toolCallId = toolCallId();
        ToolContext context = withToolCallId(toolContext, toolCallId);
        // 开始那一条先写，结束那一条在两条出口各写一次：只有结束的话，
        // 「这个工具跑了多久」和「两个并发调用谁先开始」都只能靠时间戳猜。
        AuditEvent.Scope scope = ToolCallScopes.scopeOf(context);
        toolStarted(scope, toolInput, toolCallId);
        try {
            String result = delegate.call(toolInput, context);
            toolFinished(scope, toolInput, null, toolCallId);
            count("ok");
            return result;
        }
        catch (RuntimeException failure) {
            // 转人工（ADR-0053）不是故障：调用确实没执行，但等批准之后还能过。
            // 记成 failed 的话，「工具失败率」会把「等人批」算进去——监控上看到的是事故，实际是流程。
            if (failure instanceof ApprovalPendingStop) {
                awaitingApproval(scope, toolInput, toolCallId);
                throw failure;
            }
            // 抛异常也是一次「发生过的调用」：审计里它是 finished + failed，
            // 与被拒绝（根本没执行）是两件事——修法与改配置完全不同。
            toolFinished(scope, toolInput, failure.getClass().getSimpleName(), toolCallId);
            markFailure(failure);
            count("error", ToolFailure.of(failure).code().code());
            throw failure;
        }
    }

    /**
     * 一次「挂起等批」的调用怎么记账。
     *
     * <p>结局是 {@code blocked}，不是 {@code failed}：这一条没有开始跑、也没有跑坏，它停在审批这一道闸上。与
     * 「被拒绝」共用 {@code tool_blocked} 是现状的取舍——词表是与外部 schema 对齐的闭合表，为一个中间状态加值
     * 要连迁移与配对约束一起动；要细分就看有没有对应的 {@code approval_request} 行。
     */
    private void awaitingApproval(AuditEvent.Scope scope, String toolInput, String toolCallId) {
        if (audit != null) {
            audit.rejected(scope, toolName, toolInput, toolCallId);
        }
        count("blocked", ToolFailureCode.BLOCKED.code());
    }

    
        /** 写开始那条审计事件。写不写得上与这次调用无关——审计缺一行不该把工具打成失败。 */
    private void toolStarted(AuditEvent.Scope scope, String toolInput, String toolCallId) {
        if (audit != null) {
            audit.toolStarted(scope, toolName, toolInput, toolCallId);
        }
    }

    /**
     * 写结束那条审计事件。
     *
     * @param failure 异常类型名；null 表示正常返回
     * @param toolCallId 这次调用的编号，可为 null
     */
    private void toolFinished(AuditEvent.Scope scope, String toolInput, String failure,
                              String toolCallId) {
        if (audit != null) {
            audit.toolFinished(scope, toolName, toolInput, failure, toolCallId);
        }
    }

    /**
     * 这次调用在框架里的编号。
     *
     * <p>从当前观测取，不从参数、不从上下文取：{@code DefaultToolCallingManager} 建
     * {@code ToolCallingObservationContext} 时把 {@code toolCall.id()} 放了进去（{@code :313-316}），然后在
     * 它的 {@code observe(...)} 里调工具（{@code :321-328}）。所以回调执行时那一条就在 scope 上。
     *
     * <p>取不到就返回 {@code null}，不编一个 UUID：编出来的 id 会让「同参数两次调用」看起来可分，实际每次都
     * 不一样。取不到有三种情形——没开观测（NOOP）、provider 没给 id、回调不是从工具循环里进来的。
     *
     * <p>必须在 {@link #openSpan()} 之前调：span 一开，当前观测就换成它自己，再读只能读到自己。
     *
     * @return 调用编号；读不到时为 null
     */
    private String toolCallId() {
        Observation current = observations.getCurrentObservation();
        // 编号在 context 上，不在 Observation 对象上：框架建的是 ToolCallingObservationContext。
        if (current == null || !(current.getContext() instanceof ToolCallingObservationContext toolCall)) {
            return null;
        }
        String id = toolCall.getToolCallId();
        return id == null || id.isBlank() ? null : id;
    }

    /**
     * 把编号放进上下文再往内传。
     *
     * <p>必须新建一个 {@link ToolContext}：它的 map 在构造时就被 {@code unmodifiableMap} 包住了
     * （Spring AI {@code ToolContext:52-54}），往原实例里 put 会抛。
     *
     * <p>取不到编号时返回同一个实例：不新建一层、也不留一个值为 null 的键——那会让「没有这个能力」与「这次调用
     * 没有编号」在下游看起来一样。
     *
     * @param toolContext 框架传进来的上下文，可为 null（单参路径不会走到这里）
     * @param toolCallId 调用编号，可为 null
     * @return 带编号的上下文
     */
    private static ToolContext withToolCallId(ToolContext toolContext, String toolCallId) {
        if (toolCallId == null) {
            return toolContext;
        }
        Map<String, Object> merged = new HashMap<>(
                toolContext == null ? Map.of() : toolContext.getContext());
        merged.put(ContextKeys.TOOL_CALL_ID, toolCallId);
        return new ToolContext(merged);
    }

    /**
     * 把这次失败记到当前观测的上下文上。
     *
     * <p>为什么要绕这一下：异常被 {@code ToolExecutionExceptionProcessor} 吞成一条工具结果，那条
     * {@code execute_tool} 观察不会出错，span 于是在 trace 里显示 OK——一个「访问被拒」的工具调用看起来跟成功
     * 一模一样。失败只有这里知道，记一笔让 span 结束前能读出来。
     *
     * <p>不抛、不打断：写不上就少一条属性，不该把工具的结果改掉。
     */
    private void markFailure(RuntimeException failure) {
        Observation current = observations.getCurrentObservation();
        if (current != null) {
            current.getContext().put(LlmContentObservationHandler.CONTEXT_TOOL_FAILURE,
                    failure.getClass().getSimpleName());
        }
    }

    /**
     * 记一次调用。
     *
     * <p>{@code reason} 是失败的种类：只有 {@code outcome} 时看得见「失败了」，看不见是超时、被拦还是代码抛错，
     * 而这三件事的处置完全不同。成功那一路写 {@code none}，让同一个指标名下所有序列的标签集一致——标签集不一致
     * 时，按 outcome 聚合的查询会漏掉一部分。
     *
     * @param outcome ok / blocked / error
     * @param reason 失败种类，成功时为 {@code null}
     */
    private void count(String outcome, String reason) {
        if (registry == null) {
            return;
        }
        Counter.builder(TOOL_CALLS)
                .description("工具调用次数")
                .tag("tool", toolName)
                .tag("outcome", outcome)
                .tag("reason", reason == null ? "none" : reason)
                .register(registry)
                .increment();
    }

    private void count(String outcome) {
        count(outcome, null);
    }
}
