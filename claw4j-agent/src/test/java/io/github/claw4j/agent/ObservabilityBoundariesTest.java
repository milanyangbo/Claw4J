package io.github.claw4j.agent;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

/**
 * {@code claw4j-observability} 的两条边界（ADR-0056）：不认 agent，但**要**认 model。
 *
 * <p>规则写在 {@code claw4j-agent} 而不是新模块自己那里，理由与 {@code ToolAccessBoundariesTest}
 * 一样：一条能红的规则，两边的类都得在同一份 classpath 上。agent 同时看得见 agent、
 * observability、model。
 *
 * <p><b>哪一条靠谁挡</b>：
 *
 * <ul>
 *   <li>{@code agent..}：主要靠 <b>Maven 反应堆</b>——agent 依赖 observability，反向再声明一次
 *       就是环，构建直接失败。规则留着是因为最容易踩的那一脚是「把 {@code MeteredToolCallback}
 *       也搬过去」：它同时写审计，搬了就要 import {@code governance.audit}。</li>
 *   <li>{@code model..} 的正向那条：这是与 toolaccess 的区别所在。toolaccess 不认识 model，
 *       observability 必须认识——「用了哪个模型、省了多少缓存、推理到哪一档」本身就是 span 属性。
 *       所以这里不是「不许依赖」，而是「必须依赖」，反过来写。</li>
 * </ul>
 */
@AnalyzeClasses(packages = {"io.github.claw4j.observability", "io.github.claw4j.agent",
        "io.github.claw4j.model"}, importOptions = ImportOption.DoNotIncludeTests.class)
class ObservabilityBoundariesTest {

    @ArchTest
    static final ArchRule observabilityDependsOnNothingAboveModel =
            noClasses().that().resideInAPackage("io.github.claw4j.observability..")
                    .should().dependOnClassesThat()
                    .resideInAnyPackage("io.github.claw4j.agent..", "io.github.claw4j.toolaccess..",
                            "io.github.claw4j.rag..", "io.github.claw4j.channel..");

    /**
     * 反方向的一条：它<b>必须</b>看得见模型层，否则「用了哪个模型」这类属性只能从别处猜。
     *
     * <p>点 {@code LlmContentObservationHandler} 而不是整包：整包「每个类都依赖 model」不成立，
     * 只有它与自动配置那两个类真的在读 {@code CacheUsage} / {@code ModelRole}。
     */
    @ArchTest
    static final ArchRule theSpanAttributesComeFromTheModelLayer =
            classes().that().haveSimpleName("LlmContentObservationHandler")
                    .should().dependOnClassesThat()
                    .resideInAPackage("io.github.claw4j.model..");
}
