package io.github.claw4j.app;

import io.github.claw4j.persona.Persona;
import io.github.claw4j.persona.PersonaCatalog;
import io.github.claw4j.persona.PromptComposition;
import io.github.claw4j.persona.PromptParts;
import io.github.claw4j.persona.PromptSection;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 把通用段落搬进 {@code shared/} 之后，拼出来的提示词必须与搬之前逐字相同。
 *
 * <p>为什么这条值得单独一个类：搬家最容易出的错不是"拼错"，是"少一个空行、标题掉一级"。
 * 那种差异模型读得出来、人看不出来，而且它不在任何一份 diff 的标题上——评审时没人会逐字节比
 * 两千字的正文。
 *
 * <p>基准是 {@code legacy-assistant-body.md}：搬家前那一份人设的正文，从提交里取出来存成资源，
 * 之后谁改示例人设都不影响它。它不属于"过期的快照"，恰恰相反——它是这次迁移的唯一凭据。
 *
 * <p>2026-12-05：{@code shared/working-style.md} 有意新增了「多步任务怎么推进」一节
 * （{@code .scratch/demo-step-fixes/01}），基准文件随之换成含该节的新版本。这条用例守的是
 * 「搬迁没有顺手改内容」，不是「人设永远不许改」——真要改内容，就得像这次一样连基准一起改，
 * 并在票面留一句为什么。
 */
class PersonaSectionsTest {

    private static final ZonedDateTime NOW = ZonedDateTime.of(
            2026, 11, 3, 20, 28, 0, 0, ZoneId.of("Asia/Shanghai"));

    @Test
    @DisplayName("搬进 shared/ 之后，稳定段与搬家前逐字相同")
    void migrationKeepsTheComposedPromptByteIdentical() throws IOException {
        PersonaCatalog.Catalog catalog = PersonaCatalog.load(examplesAgents(), "assistant");
        PromptParts parts = PromptComposition.composeParts(catalog.selected(), catalog.sections(),
                List.of(), NOW);

        assertThat(parts.stable())
                .as("人设正文 + 两段共享段 + 外部内容声明，必须与搬家前那份正文加声明一模一样；"
                        + "差一个空行都说明这次迁移顺手改了内容")
                .isEqualTo(legacyBody() + PromptComposition.UNTRUSTED_SECTION);
    }

    @Test
    @DisplayName("sections 按人设声明的顺序接在正文之后")
    void sectionsFollowTheBodyInDeclaredOrder() throws IOException {
        PersonaCatalog.Catalog catalog = PersonaCatalog.load(examplesAgents(), "assistant");
        Persona persona = catalog.selected();

        assertThat(persona.sections()).containsExactly(
                "shared/working-style.md", "shared/house-rules.md");

        String stable = PromptComposition.composeParts(persona, catalog.sections(), List.of(), NOW)
                .stable();
        int body = stable.indexOf("# 你是谁");
        int working = stable.indexOf("## 怎么接活");
        int house = stable.indexOf("## 记忆");
        int untrusted = stable.indexOf("## 外部内容");

        assertThat(body).as("正文在最前").isZero();
        assertThat(working).as("第一段共享段接着正文").isGreaterThan(body);
        assertThat(house).as("第二段在它之后").isGreaterThan(working);
        assertThat(untrusted).as("外部内容声明在全部规矩之后").isGreaterThan(house);
    }

    @Test
    @DisplayName("每段共享段只出现一次：搬家没把同一段留两处")
    void eachSectionAppearsOnce() throws IOException {
        PersonaCatalog.Catalog catalog = PersonaCatalog.load(examplesAgents(), "assistant");
        String stable = PromptComposition.composeParts(catalog.selected(), catalog.sections(),
                List.of(), NOW).stable();

        for (PromptSection section : catalog.sections()) {
            String heading = section.text().lines().findFirst().orElseThrow();
            assertThat(countOf(stable, heading))
                    .as("标题 %s 出现次数", heading)
                    .isEqualTo(1);
        }
    }

    private static int countOf(String text, String needle) {
        List<Integer> hits = new ArrayList<>();
        int from = 0;
        while (true) {
            int at = text.indexOf(needle, from);
            if (at < 0) {
                return hits.size();
            }
            hits.add(at);
            from = at + needle.length();
        }
    }

    /** 搬家前那一份正文：从 {@code src/test/resources} 取，不从示例目录取。 */
    private static String legacyBody() throws IOException {
        try (InputStream in = PersonaSectionsTest.class.getResourceAsStream(
                "/persona/legacy-assistant-body.md")) {
            assertThat(in).as("基准文件不见了：这条用例的全部判据都靠它").isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).strip();
        }
    }

    /**
     * 示例人设目录。从工作目录往上找 {@code examples/agents}：Maven 跑的是模块目录，
     * IDE 里可能从根跑，写死相对路径只会在其中一种里成立。
     */
    private static Path examplesAgents() {
        Path current = Path.of(System.getProperty("user.dir")).toAbsolutePath();
        while (current != null) {
            Path candidate = current.resolve("examples/agents");
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("从 " + System.getProperty("user.dir")
                + " 往上找不到 examples/agents，这条用例要读仓库里那一份。");
    }
}
