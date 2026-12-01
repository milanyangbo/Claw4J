package io.github.claw4j.agent;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * {@code claw4j-governance} 的边界：它只认 core，不认排在 core 之上的任何一层（ADR-0057）。
 *
 * <p>规则写在 {@code claw4j-agent} 而不是 governance 自己那里，理由与
 * {@code ToolAccessBoundariesTest} 一样：一条能红的规则，两边的类都得在同一份 classpath 上。
 * 写在 governance 自己的测试里，agent 与 model 的包根本不在那份 classpath 上，
 * 规则会匹配到零个类然后报绿。
 *
 * <p><b>哪一条靠谁挡</b>：
 *
 * <ul>
 *   <li>{@code agent..}：主要靠 <b>Maven 反应堆</b>——agent 依赖 governance，反向再声明一次就是环，
 *       构建直接失败，到不了这条规则。留着是因为最容易踩的那一脚是把
 *       {@code ToolCallScopes} 或者某个会话键的读法顺手挪过去，而环的报错信息不会告诉读代码的人
 *       这是架构边界。</li>
 *   <li>{@code model..}：靠这条规则。加 model 不构成环，pom 里多一行声明就能过编译，只有这里会红。
 *       这一条最需要拦：审计要记"这次用了哪个模型、花了多少 token"是随手就想加的东西，
 *       而它一旦成立，治理就再也切不掉了。</li>
 *   <li>{@code toolaccess..} / {@code observability..}：同上，也不构成环。度量与准入都是排在
 *       governance 之上的层，往下看一眼不报错，但会把两个模块焊在一起。</li>
 *   <li>{@code rag..} / {@code channel..}：它们现在不在本模块的 classpath 上，写在规则里是为了让
 *       "governance 不认识它们"这句话在代码里有一处落点，而不是只写在 ADR 里。</li>
 * </ul>
 */
@AnalyzeClasses(packages = {"io.github.claw4j.governance", "io.github.claw4j.agent",
        "io.github.claw4j.model", "io.github.claw4j.toolaccess", "io.github.claw4j.observability"},
        importOptions = ImportOption.DoNotIncludeTests.class)
class GovernanceBoundariesTest {

    @ArchTest
    static final ArchRule governanceDependsOnNothingAboveCore =
            noClasses().that().resideInAPackage("io.github.claw4j.governance..")
                    .should().dependOnClassesThat()
                    .resideInAnyPackage("io.github.claw4j.agent..", "io.github.claw4j.model..",
                            "io.github.claw4j.toolaccess..", "io.github.claw4j.observability..",
                            "io.github.claw4j.rag..", "io.github.claw4j.channel..");
}
