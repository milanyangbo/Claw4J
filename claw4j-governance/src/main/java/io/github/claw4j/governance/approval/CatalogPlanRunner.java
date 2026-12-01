package io.github.claw4j.governance.approval;

import io.github.claw4j.domain.ContextKeys;
import io.github.claw4j.domain.principal.Principal;
import io.github.claw4j.domain.principal.ToolPolicyContext;
import io.github.claw4j.exec.sandbox.SandboxProperties;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * 照着冻结件跑一次已经批准的调用：取回调、拼上下文、调它（ADR-0053 裁决 2）。
 *
 * <p><b>为什么取的是 catalog 那份而不是容器里的裸回调</b>：裸 {@code ToolCallback} 外面没有审批闸，
 * 走到 exec 后端时端口会再登记一条 pending——用户刚批完，立刻又冒出一条没人看的请求。
 * catalog 那份的闸在上面，看到上下文里的批准编号就放行。
 *
 * <p><b>为什么不用 {@code ToolCatalog#byName}</b>：它按 {@code anonymous()} 解析，而那份上下文的
 * {@code sandboxed=false}，开了沙箱的部署里 {@code Bash} 会被筛掉，于是批准之后取不到工具。
 * 这里按「通道 + 发起人 + 部署的沙箱档」重建一份，与主链造上下文的口径一致。
 * 少掉的是「按模型」「按群」两层，不会放宽：工具名来自审批行，是模型发起时已经拿到过的那一个。
 *
 * <p><b>为什么必须有 {@code APPROVAL_ID}</b>：闸认的就是它。没有它，这一趟会被当成模型新发起的
 * 调用，重新登记一条待批。
 *
 * <p>入参是「按上下文解析清单」这个函数而不是 {@code ToolCatalog} 本身：生产传
 * {@code catalog::toolsFor}，用例传一份固定的清单——两条路走的是<b>同一个类</b>，
 * 不会出现"测试里能跑、生产里是另一套"。
 */
public final class CatalogPlanRunner implements ApprovedPlanRunner {

    private final Function<ToolPolicyContext, List<ToolCallback>> tools;

    /** 部署级的沙箱档，可能为 {@code null}（没配沙箱）。它不是每轮变量，所以照配置判一次就够。 */
    private final SandboxProperties sandbox;

    /**
     * @param tools 按本轮上下文解析工具清单（生产是 {@code catalog::toolsFor}），必填
     * @param sandbox 沙箱配置，可为 {@code null}
     */
    public CatalogPlanRunner(Function<ToolPolicyContext, List<ToolCallback>> tools,
                             SandboxProperties sandbox) {
        this.tools = tools;
        this.sandbox = sandbox;
    }

    @Override
    public String run(Approved plan) {
        if (plan.owner() == null || plan.owner().isBlank()) {
            // 没有发起人就没有执行身份。批准行里 owner 是必填，走到这里说明数据坏了。
            throw new IllegalStateException("这条批准没有发起人，不知道以谁的身份执行");
        }
        ToolCallback callback = tools.apply(ToolPolicyContext.of(plan.channel(), plan.owner())
                        .withSandboxed(sandbox != null && sandbox.containerized()))
                .stream()
                .filter(one -> one.getToolDefinition().name().equals(plan.toolName()))
                .findFirst()
                // 取不到就是取不到：换成清单里随便一个，等于执行了另一件没被批过的事。
                .orElseThrow(() -> new IllegalStateException(
                        "批准之后取不到工具 " + plan.toolName() + "（它可能已经下线）"));
        return callback.call(plan.argsJson(), contextOf(plan));
    }

    /**
     * 拼这一次调用的工具上下文。
     *
     * <p>身份用<b>发起人</b>，不是审批人：审批人的权限通常更大，用他执行等于提权。
     *
     * @param plan 已批准的计划
     * @return 工具上下文
     */
    private static ToolContext contextOf(Approved plan) {
        Map<String, Object> values = new HashMap<>();
        values.put(ContextKeys.PRINCIPAL, new Principal(plan.owner()));
        // 这一趟在审计里要能单独认出来，同时又能顺着编号找回那条批准。
        values.put(ContextKeys.EXECUTION_ID, "rerun:" + plan.approvalId());
        values.put(ContextKeys.APPROVAL_ID, plan.approvalId());
        put(values, ContextKeys.CHANNEL, plan.channel());
        put(values, ContextKeys.CHAT_REF, plan.chatRef());
        put(values, ChatMemory.CONVERSATION_ID, plan.sessionKey());
        return new ToolContext(values);
    }

    private static void put(Map<String, Object> values, String key, String value) {
        if (value != null && !value.isBlank()) {
            values.put(key, value);
        }
    }
}
