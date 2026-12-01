package io.github.claw4j.agent.approval;

import io.github.claw4j.agent.observability.MeteredToolCallback;

import io.github.claw4j.agent.audit.ToolCallAudit;
import io.github.claw4j.domain.ContextKeys;
import io.github.claw4j.domain.port.Approvals;
import io.github.claw4j.domain.principal.Principal;
import io.github.claw4j.exec.ApprovalPendingStop;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;

import java.util.Optional;

/**
 * 给"声明了要人批"的工具套一层闸：执行前问一次（票 05）。
 *
 * <p><b>待批时抛 {@link ApprovalPendingStop}，不回工具结果</b>（ADR-0053）。原来的写法是回一条
 * "这个动作要先审批"的结果，模型拿到它还会再说一段——而它说的那段可以是"已经做完了"。
 * 现在由工具循环停下，用户看到的是带编号的固定文案，模型没有第二次发言机会。
 *
 * <p>拒绝（明确说不）与"没带身份"仍回工具结果：那两条的下一步是"换个人/找管理员"，
 * 模型解释一句有信息量；待批的下一步是"等人"，模型说什么都是多余的。
 *
 * <p>为什么只挂在声明了要审批的工具上：读、检索这类工具每读一次弹一次审批，人两天就学会闭眼点
 * 批准。它那边的对应物也一样——{@code write} / {@code edit} 走沙箱与策略，不走审批。
 *
 * <p>"哪些工具有这道闸"由 {@link ApprovalRequiredTools} 决定，不看权限登记表。后者在 ADR-0030
 * 的阶段 4 整个删掉（权限只在清单级），这份名单是它消失之后"哪些要人批"唯一的落点。
 */
public class ApprovalRequiredToolCallback implements ToolCallback {

    /** 没带身份时那句话的前缀。判据是「这一轮说不清是谁」，与「等他批」不是同一件事。 */
    public static final String DENIAL_PREFIX = "没有权限";

    /**
     * 等审批那句话的前缀。
     *
     * <p>与 {@link #DENIAL_PREFIX} 分开：这两件事的下一步动作不同——「没有权限」要找管理员，
     * 「等你批」要找审批人点一下。它们原来都住在鉴权 Advisor 上，那个类在
     * ADR-0030 里整块下线之后，这句话跟着唯一还会用到它的地方搬到这里。
     */
    public static final String APPROVAL_PREFIX = "这个动作要先审批";

    private final ToolCallback delegate;

    private final Approvals approvals;

    private final ToolCallAudit audit;

    /**
     * 包一层。
     *
     * @param delegate 被包的工具，必填
     * @param approvals 审批（兑现 + 登记），必填
     */
    public ApprovalRequiredToolCallback(ToolCallback delegate, Approvals approvals) {
        this(delegate, approvals, null);
    }

    /**
     * 包一层，并把"这次执行是哪条批准放行的"交给审计。
     *
     * <p>这个配对只有这一处知道：兑现发生在闸里，兑出来的是哪条批准，而写审计要的是
     * 这一轮的 executionId——两样都在这里合得上。曾经住在鉴权 Advisor 上，那个类在 ADR-0030
     * 里下线时这一段跟着不见了，结果是审计里那些行再也没带过 {@code approval_id}
     * （"这次执行是哪次批准的"整条链断在中间，且不报错）。
     *
     * @param delegate 被包的工具，必填
     * @param approvals 审批（兑现 + 登记），必填
     * @param audit 审计落点，可以为 {@code null}（不带审计的测试链路）
     */
    public ApprovalRequiredToolCallback(ToolCallback delegate, Approvals approvals, ToolCallAudit audit) {
        this.delegate = java.util.Objects.requireNonNull(delegate, "delegate");
        this.approvals = java.util.Objects.requireNonNull(approvals, "approvals");
        this.audit = audit;
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return delegate.getToolDefinition();
    }

    @Override
    public ToolMetadata getToolMetadata() {
        return delegate.getToolMetadata();
    }

    @Override
    public String call(String toolInput) {
        return call(toolInput, null);
    }

    /**
     * 先问一句有没有批准，再决定跑不跑。
     *
     * <p>没有身份时直接回一条拒绝结果，而不是抛异常：抛出去在框架那一侧会被包成工具错误，
     * 模型看到的只是一句"出错了"，而真正的原因是"这次调用不知道是谁发的"。
     *
     * @param toolInput 模型给的参数，必填
     * @param toolContext 工具上下文，身份与会话从这里取，可以为 {@code null}
     * @return 工具结果；没批准时是一条带理由的拒绝结果
     */
    @Override
    public String call(String toolInput, ToolContext toolContext) {
        String toolName = getToolDefinition().name();
        Principal principal = principalOf(toolContext);
        if (principal == null) {
            // 再等也不会通过：审计里这是 blocked，不是 failed（ADR-0037 票 01）。
            // 而且只有这一条——动作没有开始，就没有 started 那条。
            blocked(toolContext, toolName, toolInput);
            return DENIAL_PREFIX
                    + "：这次调用没有携带身份，声明了要审批的工具一律不放行。";
        }
        Optional<String> digest = ToolCallAudit.digest(toolName, toolInput);
        if (digest.isEmpty()) {
            return "这个工具的参数不是一段完整的 JSON 对象，没有执行：" + toolName;
        }
        // 只兑现一次：redeem 会把那条批准标成用掉，第二次调用拿到的必然是空。
        Optional<Approvals.Grant> redeemed =
                approvals.redeem(principal.userId(), toolName, digest.get());
        if (redeemed.isPresent()) {
            // 把"这条批准放行了这次执行"交给审计，紧挨着执行那一下。分开写就会有人只改一边。
            if (audit != null) {
                audit.granted(text(toolContext, ContextKeys.EXECUTION_ID), toolName, digest.get(),
                        redeemed.get().id());
            }
            return delegate.call(toolInput, toolContext);
        }
        // 冻结件一定要存（ADR-0053）：批准之后由框架照着它执行，不再问模型要参数。
        // 与 exec 那条同口径——批准的凭据是"那一次调用原文"，不是"某个工具名 + 指纹"。
        Optional<String> approvalId = approvals.ask(new Approvals.Ask(
                text(toolContext, ContextKeys.EXECUTION_ID), principal.userId(), toolName, digest.get(),
                toolInput, originOf(toolContext, principal), toolInput, false));
        // 两条路都写一条 finished/blocked：这个工具这次没有执行，是工具侧的事实。
        // 与审批行不重复——那一行回答"批没批、谁批的"，这一行回答"这个工具被挂起了"。
        // 记成 failed 是不对的（ADR-0053）：没跑坏，是停在闸上。
        blocked(toolContext, toolName, toolInput);
        if (approvalId.isEmpty()) {
            // 登记都没登记上：这一条在修好之前同样永远不会被放行，与"没有身份"同一个结局。
            return denial(null);
        }
        // 登记上了 = 真的在等人批。这一轮到此为止（ADR-0053）：交回一条工具结果的话，模型会拿到
        // 第二次发言机会，把这一轮说成"已经做完了"。抛出去让工具循环停下，文案由
        // ApprovalPendingStop 统一给（带编号）。
        throw new ApprovalPendingStop(approvalId.get(), toolName);
    }

    /**
     * 记一条「被拦下」。
     *
     * <p>没装审计（测试链路、裁剪部署）时什么都不写——记账不该成为拒绝的前置条件。
     *
     * @param toolContext 工具上下文，可为 null
     * @param toolName 工具名
     * @param toolInput 参数原文，只用来算指纹
     */
    private void blocked(ToolContext toolContext, String toolName, String toolInput) {
        if (audit != null) {
            // 编号通常在这是 null：这一层在计量层之外，键还没被写进上下文（见
            // MeteredToolCallback#toolCallIdOf 的注释）。仍然读一次而不是写死 null——
            // 哪天顺序变了，这里自动就对了。
            audit.rejected(MeteredToolCallback.scopeOf(toolContext), toolName, toolInput,
                    MeteredToolCallback.toolCallIdOf(toolContext));
        }
    }

    /**
     * 没批准时那条工具结果。
     *
     * <p>四句都要说清：没有执行、不要重试同一个调用、没有新的输出、向用户说明原因。少一句，
     * 模型就会把同一个调用原样再发一遍——而那既不会变成批准，又会把真正的进展挤掉。
     *
     * @param approvalId 审批编号；没登记上时为 {@code null}
     * @return 工具结果文本
     */
    private static String denial(String approvalId) {
        StringBuilder text = new StringBuilder(APPROVAL_PREFIX)
                .append("：这个动作要先审批，所以它没有执行，也没有新的输出。");
        if (approvalId == null) {
            text.append("这一次也没能登记成审批请求（没有审批设施，或者库写不进去），")
                    .append("所以在修好之前它不会被放行。");
        } else {
            text.append("审批编号 ").append(approvalId)
                    .append("，批准之后会接着做，不用重新说明背景。");
        }
        return text.append("不要重试同一个调用：再发一次既不会变成批准，也不会生成新的审批；")
                .append("向用户说明这个动作在等谁批准。").toString();
    }

    /**
     * 这条请求从哪段对话来。没有会话键时为 {@code null}——那时结论落得下来，但没有"接着做"。
     *
     * @param toolContext 工具上下文，可以为 {@code null}
     * @param principal 发起人
     * @return 来处
     */
    private static Approvals.Origin originOf(ToolContext toolContext, Principal principal) {
        String sessionKey = text(toolContext, ChatMemory.CONVERSATION_ID);
        if (sessionKey == null) {
            return null;
        }
        return new Approvals.Origin(sessionKey, text(toolContext, ContextKeys.CHANNEL),
                text(toolContext, ContextKeys.CHAT_REF), principal);
    }

    private static Principal principalOf(ToolContext toolContext) {
        if (toolContext == null) {
            return null;
        }
        Object value = toolContext.getContext().get(ContextKeys.PRINCIPAL);
        return value instanceof Principal principal ? principal : null;
    }

    private static String text(ToolContext toolContext, String key) {
        if (toolContext == null) {
            return null;
        }
        Object value = toolContext.getContext().get(key);
        return value instanceof String text && !text.isBlank() ? text : null;
    }
}
