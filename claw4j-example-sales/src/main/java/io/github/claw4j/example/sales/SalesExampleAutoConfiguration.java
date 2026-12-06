package io.github.claw4j.example.sales;

import io.github.claw4j.domain.principal.ToolFilter;
import io.github.claw4j.domain.principal.ToolTier;
import io.github.claw4j.domain.principal.ToolTierRegistry;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.Arrays;
import java.util.List;

/**
 * 示例插件的装配。这个类就是第三方工具插件长什么样，可以整份照抄。
 *
 * <p>它做三件事，与框架之间只通过两个契约打交道：把 {@link SalesTools} 暴露成
 * {@code ToolCallbackProvider}，Agent 侧只认这个类型，不认识 {@code querySales}；登记工具属于哪个
 * 能力档，清单组装处只认 {@link ToolTierRegistry}（P09）。两者都不让位，容器里可以有来自好几个
 * 来源的 provider 与画像表，收集方按列表收。
 *
 * <p>它曾经还登记"这个工具会碰哪些表、需要什么动作"，那张表随权限登记表在
 * ADR-0030 里整块下线：这个插件现在只回答"我提供哪个工具、它属于哪一档"，业务数据范围是
 * 第二步的事。
 *
 * <p>不在框架包里（{@code tool} / {@code exec} 那一层）：它是一份业务示例，不是框架能力。框架模块里放业务的结果
 * 是装了框架就等于装了业务表，而这个类证明的是相反的路径：一个只依赖 {@code claw4j-core} 与
 * Spring AI 的 jar，加一行依赖就能接进来，拿掉它框架照常启动。
 *
 * <p>关掉它用 {@code claw4j.example.sales.enabled=false}。示例插件必须给得出怎么关掉它的答案，
 * 否则它就不是插件、是内置功能。
 */
@AutoConfiguration(afterName = "org.springframework.boot.jdbc.autoconfigure.JdbcClientAutoConfiguration")
@ConditionalOnProperty(prefix = "claw4j.example.sales", name = "enabled",
        havingValue = "true", matchIfMissing = true)
@EnableConfigurationProperties(SalesProperties.class)
public class SalesExampleAutoConfiguration {

    /** 工具名。权限表与档位表都按它登记，写两份字面量迟早会漂。 */
    private static final String TOOL_NAME = "querySales";

    /**
     * 退款事实查询的名字。与 {@code querySales} 一样单独列出来：三处（来源、过滤、画像）都要它，
     * 写两遍字面量的后果是"清单里有一个、画像表里没有"，而那在启动时表现为点名一个陌生的工具。
     */
    private static final String REFUND_TOOL_NAME = "refundStatusBreakdown";

    /**
     * 真实的数据源实现：只读事务加行上限。没有 {@code JdbcClient} 就不注册，
     * 让没配数据库表现为没有工具可调，而不是启动时炸在一个没人看得懂的地方。
     *
     * <p>@code afterName} 是必须的：自动配置按类名排序，{@code io.github.claw4j.*} 排在 {@code org.spr
     * ingframework.*} 前面，于是本类的条件会在 Boot 自己的 {@code JdbcClient} bean 注册之前求值，
     * {@code @ConditionalOnBean(JdbcClient.class)} 永远为假，真实执行器永远不注册， 工具静默消失，
     * 排查时看到的是模型没有可用工具。
     */
    @Bean
    @ConditionalOnMissingBean(ReadOnlySqlExecutor.class)
    @ConditionalOnBean(JdbcClient.class)
    public ReadOnlySqlExecutor salesReadOnlySqlExecutor(JdbcClient jdbc,
                                                        PlatformTransactionManager transactionManager) {
        return new JdbcReadOnlySqlExecutor(jdbc, transactionManager);
    }

    /**
     * 工具来源：一个 provider 就是这一层有哪些工具。
     *
     * <p>写 {@code @ConditionalOnMissingBean(ToolCallbackProvider.class)}：
     * 那条条件会在容器里已有 provider 时让位，于是 MCP、别的插件一旦先注册，
     * {@code querySales} 就静默消失， 模型手上没这个工具，于是它开始编答案。容器里本来就该有多个来源，
     * 让位等于随机少一种。
     */
    @Bean
    @ConditionalOnBean(ReadOnlySqlExecutor.class)
    public ToolCallbackProvider salesToolCallbackProvider(ReadOnlySqlExecutor executor,
                                                          SalesProperties properties) {
        ToolCallbackProvider all = MethodToolCallbackProvider.builder()
                .toolObjects(new SalesTools(executor), new RefundTools(null))
                .build();
        if (properties.toolFilter().filtersNothing()) {
            // 不筛时原样交出去：包一层 lambda 会让"这条路径与没加过滤之前完全一样"多一个需要证明的点。
            return all;
        }
        return () -> Arrays.stream(all.getToolCallbacks())
                .filter(callback -> properties.toolFilter().matches(callback.getToolDefinition().name()))
                .toArray(ToolCallback[]::new);
    }

    /**
     * 画像：{@code {CODING, MESSAGING}}，并按<b>外部工具</b>登记（ADR-0030 裁决一）。
     *
     * <p>务工具与 OpenClaw 的 {@code bundle-mcp} 同等待遇：
     * {@code coding} 与 {@code messaging} 都含它、{@code minimal} 不含。
     * 查数既不是"碰机器"也不是"自主行动"，所以它不该被关在 coding 里；但它也不是地基，
     * 所以 minimal 看不见它。
     */
    @Bean
    @ConditionalOnBean(ReadOnlySqlExecutor.class)
    public ToolTierRegistry salesToolTierRegistry(SalesProperties properties) {
        List<String> names = new java.util.ArrayList<>();
        if (exposed(properties)) {
            names.add(TOOL_NAME);
        }
        if (exposed(properties, REFUND_TOOL_NAME)) {
            names.add(REFUND_TOOL_NAME);
        }
        return ToolTierRegistry.external(names, ToolTier.CODING, ToolTier.MESSAGING);
    }

    /**
     * 这个工具在不在。
     *
     * <p>三处（工具来源、权限、画像）都问它，而不是各写一遍 {@code toolFilter.matches(...)}：
     * 三处的判据必须相同，否则会出现"清单里有它但权限表没有"这种最难查的组合。
     */
    private static boolean exposed(SalesProperties properties) {
        return properties.toolFilter().matches(TOOL_NAME);
    }

    /**
     * 同 {@link #exposed(SalesProperties)}，但按给定的工具名问。两个工具各有各的过滤结论，
     * 用一个布尔值代表全部会把"只关了 querySales"变成"两个都还在"。
     *
     * @param properties 插件配置
     * @param toolName   工具名
     * @return 这个工具在不在
     */
    private static boolean exposed(SalesProperties properties, String toolName) {
        return properties.toolFilter().matches(toolName);
    }
}
