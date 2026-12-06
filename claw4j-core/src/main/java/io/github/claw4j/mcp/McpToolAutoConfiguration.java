package io.github.claw4j.mcp;

import io.github.claw4j.domain.principal.ToolTierRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.context.annotation.Bean;

import java.util.List;

/**
 * MCP 这一层的装配：容器里有几个 {@link McpServerEndpoint}，就有几个 MCP 工具来源。
 *
 * <p>加一个 MCP server 不改这里的代码：往容器里多放一个端点 bean 即可。一个端点都没有时这两个 bean 都
 * 不注册，于是「没配 MCP」表现为没有 MCP 工具，而不是启动失败。
 *
 * <p>两个来源各出一个 provider，所以不卡 {@code @ConditionalOnMissingBean}：那条条件让后注册的那个静默
 * 不出现，它的工具从此在清单里消失。多份来源是设计上允许的，收集方按列表收。
 */
@AutoConfiguration
public class McpToolAutoConfiguration {

    /**
     * 每个端点一条连接。连接在构造期内试一次，连不上记 DOWN、后台按 30 秒起翻倍退避重试，工具在该
     * server 恢复之后的下一次解析里出现；点名了没导出的工具、重名的，启动失败（见 {@link McpToolProvider}
     * 的类注释）。
     */
    @Bean
    @ConditionalOnBean(McpServerEndpoint.class)
    public McpToolProvider mcpToolProvider(ObjectProvider<McpServerEndpoint> endpoints,
                                          ObjectProvider<ObservationRegistry> observations) {
        List<McpServerEndpoint> all = endpoints.orderedStream().toList();
        return new McpToolProvider(all.stream().map(McpConnection::new).toList(),
                observations.getIfAvailable(() -> ObservationRegistry.NOOP));
    }

    /**
     * 画像：{@code {CODING, MESSAGING}}，与业务模块同一档。
     *
     * <p>MCP 工具是外部来源：可能查数据、可能调远端接口，但跑在别的进程里，不碰本机。所以它在
     * {@code coding} 与 {@code messaging} 都有、{@code minimal} 没有，与 OpenClaw 把 {@code bundle-mcp}
     * 同时放进那两个画像一致。放进 {@code full} 是错的：一个只想查数的客服型部署因此连只读 MCP 工具都拿不到。
     */
    @Bean
    @ConditionalOnBean(McpServerEndpoint.class)
    public ToolTierRegistry mcpToolTierRegistry(McpToolProvider provider) {
        return LiveMcpTiers.of(provider);
    }
}
