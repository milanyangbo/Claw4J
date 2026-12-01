package io.github.claw4j.agent;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * {@code claw4j-toolaccess} 的边界：它只认 core，不认排在 core 之上的任何一层（ADR-0055）。
 *
 * <p>规则写在 {@code claw4j-agent} 而不是新模块自己那里，是因为一条边界要能红，两边的类都得在
 * classpath 上——本模块同时看得见 toolaccess 与 agent、model。写在新模块自己的测试里的话，
 * agent 的包根本不在那份 classpath 上，规则会匹配到零个类然后报绿（这条坑记在
 * {@code CoreBoundariesTest} 的类注释里）。
 *
 * <p><b>哪一个包靠谁挡</b>，要说清，否则读的人会以为这里有四道锁：
 *
 * <ul>
 *   <li>{@code agent..}：主要靠 <b>Maven 反应堆</b>——agent 依赖 toolaccess，反向再声明一次就是
 *       环，构建直接失败，到不了这条规则。规则留着是因为它是最容易被顺手加上的那一条
 *       （"就借用一下 ToolCallBudget"），而环的报错信息不会告诉读代码的人这是架构边界。</li>
 *   <li>{@code model..}：靠这条规则。加 model 不构成环，pom 里多一行声明就能过编译，
 *       只有这里会红。</li>
 *   <li>{@code rag..} / {@code channel..}：同上。它们现在不在本模块的 classpath 上，写在这里是
 *       为了让"toolaccess 不认识它们"这句话在代码里有一处落点，而不是只写在 ADR 里。</li>
 * </ul>
 */
@AnalyzeClasses(packages = {"io.github.claw4j.toolaccess", "io.github.claw4j.agent",
        "io.github.claw4j.model"}, importOptions = ImportOption.DoNotIncludeTests.class)
class ToolAccessBoundariesTest {

    @ArchTest
    static final ArchRule toolAccessDependsOnNothingAboveCore =
            noClasses().that().resideInAPackage("io.github.claw4j.toolaccess..")
                    .should().dependOnClassesThat()
                    .resideInAnyPackage("io.github.claw4j.agent..", "io.github.claw4j.model..",
                            "io.github.claw4j.rag..", "io.github.claw4j.channel..");
}
