package io.github.claw4j.agent.advisor;

import io.github.claw4j.agent.persona.BuiltinPersona;
import io.github.claw4j.exec.ExecProperties;
import io.github.claw4j.exec.sandbox.SandboxProperties;
import io.github.claw4j.persona.PromptComposition;
import io.github.claw4j.persona.PromptParts;
import io.github.claw4j.persona.PromptSection;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.ZonedDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 沙箱那一句只在开着的时候进提示词，且只讲这一层能确定的事。
 *
 * <p>判的是四件很容易同时搞错的事：关着沙箱还告诉模型"你在容器里"（它会去容器路径找本该在宿主上的文件）；
 * 开着沙箱却没说（它照宿主路径写命令，容器里必然找不到）；把"文件工具在宿主"和"命令在容器"混成一句
 * （两个视角的路径互不通用）；以及把某个部署的目录写进代码（换个部署就是假事实）。
 */
class SandboxPromptSectionTest {

    private static final SandboxProperties OFF = SandboxProperties.defaults();

    private static final SandboxProperties ALL = new SandboxProperties(
            SandboxProperties.Mode.ALL, null, null, null, null, null);

    private static final ExecProperties ALLOWLIST =
            ExecProperties.of(ExecProperties.Mode.ALLOWLIST, null, List.of());

    /** 放行档：任何命令都跑，没有白名单这回事。 */
    private static final ExecProperties FULL = ExecProperties.of(ExecProperties.Mode.FULL, null, null);

    @Test
    @DisplayName("沙箱关着：一段都不给")
    void offGivesNothing() {
        assertTrue(SandboxPromptSection.of(OFF, FULL).isEmpty(),
                "关着沙箱还说「你在容器里」，模型会去容器路径找一个本该在宿主上的文件");
        assertTrue(SandboxPromptSection.of(null, FULL).isEmpty(), "没有这份配置的部署等于没开");
    }

    @Test
    @DisplayName("沙箱开着：容器路径真的进了系统提示词")
    void onPutsContainerPathsIntoTheSystemPrompt() {
        PromptSection section = SandboxPromptSection.of(ALL, ALLOWLIST).orElseThrow();
        PromptParts parts = PromptComposition.composeParts(BuiltinPersona.get(), List.of(section),
                List.of(), ZonedDateTime.now());

        assertTrue(parts.stable().contains(SandboxProperties.CONTAINER_WORKDIR),
                "不写容器里的工作目录，模型只会照宿主路径写命令");
        assertTrue(parts.stable().contains("宿主"),
                "还要说清宿主路径在容器里不存在，否则它以为两边是同一棵树");
        assertTrue(parts.stable().contains("文件工具不进容器"),
                "不说清楚，模型会拿 /workspace/… 去调 Read，然后得出「文件没挂载」的结论");
        assertTrue(parts.stable().contains("同一条相对路径"),
                "不说两边用同一条相对路径，模型会去猜前缀该怎么加");
        assertFalse(parts.stable().isBlank());
    }

    @Test
    @DisplayName("白名单开着才披露白名单的形状")
    void allowlistShapeOnlyWhenAllowlist() {
        assertTrue(SandboxPromptSection.text(ALLOWLIST).contains("白名单按整条命令行匹配"),
                "不披露白名单的形状，模型会把 ls 加 cat 写成一条，一次勘察换一次审批");
        assertTrue(SandboxPromptSection.text(ExecProperties.of(ExecProperties.Mode.ASK, null, null))
                        .contains("白名单按整条命令行匹配"),
                "ask 档的 security 就是 allowlist（见 ExecPolicy#expand），白名单照样是硬边界，得披露");
        assertFalse(SandboxPromptSection.text(FULL).contains("白名单"),
                "放行档没有白名单这回事，说它有会让它把一条命令拆成几次无谓的调用");
        assertFalse(SandboxPromptSection.text(null).contains("白名单"), "没有执行配置时无从判断，就不说");
    }

    @Test
    @DisplayName("不写死任何一个部署的目录")
    void noDeploymentSpecificPaths() {
        String text = SandboxPromptSection.text(ALLOWLIST);
        assertFalse(text.contains("examples/"),
                "「宿主哪个目录挂进容器」是部署的取值，写进代码换一个部署就是假事实");
        assertFalse(text.contains("/Users/"), "宿主绝对路径同理");
    }
}
