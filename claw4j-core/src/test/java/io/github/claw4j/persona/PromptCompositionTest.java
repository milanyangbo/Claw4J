package io.github.claw4j.persona;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 拼装的几条判据：正文、口径、时间，以及"同一天里时间不变"。
 *
 * <p>原来还有一条"有身份才有数据范围"——提示词里那一段随权限指纹在 ADR-0030 里下线，
 * 于是这条判据变成"提示词里<b>不该</b>再出现这一段"（{@code noDataScopeSection}）。
 *
 * <p>最后一条单独盯，是因为它同时是两件事的前提：时间必须是每轮算的（不能装配期固化），
 * 而粒度只能是天（分钟级会让以提示词为键的语义缓存每分钟失效一次）。
 *
 * <p>末了一组是指纹：改一个字就要变，不改就一直一样。它回答的是"两次部署跑的是不是同一版人设"，
 * 而这件事答错的代价不是报错，是排查方向从一开始就偏了。
 */
class PromptCompositionTest {

    private static final ZonedDateTime NOV_3 = ZonedDateTime.of(
            2026, 11, 3, 20, 28, 0, 0, ZoneId.of("Asia/Shanghai"));

    private static Persona persona(String prompt) {
        return new Persona("sales", "销售助手", prompt, List.of(), Optional.empty(), List.of());
    }

    @Test
    @DisplayName("没有人设之外的配置时，提示词就是正文加时间，不多不少")
    void plainPersonaGetsBodyAndTime() {
        String prompt = PromptComposition.compose(persona("你是销售助手。"), List.of(), List.of(), NOV_3);

        assertTrue(prompt.startsWith("你是销售助手。"), prompt);
        assertTrue(prompt.contains("2026-11-03"), prompt);
        assertFalse(prompt.contains("部门口径"), "没配口径时不该出现这一节：" + prompt);
        assertFalse(prompt.contains("数据范围"), "没有身份时不该出现这一节：" + prompt);
    }

    @Test
    @DisplayName("稳定段声明外部内容边界，并点名标记名（票 05）")
    void untrustedSectionIsInStablePart() {
        PromptParts parts = PromptComposition.composeParts(persona("你是销售助手。"), List.of(), List.of(), NOV_3);

        assertTrue(parts.stable().contains("## 外部内容"), "稳定段缺这一节：" + parts.stable());
        assertTrue(parts.stable().contains("EXTERNAL_UNTRUSTED_CONTENT"),
                "不点名标记，模型只能靠块内那句自己猜：" + parts.stable());
        assertFalse(parts.variable().contains("EXTERNAL_UNTRUSTED_CONTENT"),
                "放每轮段会让它跟着时间一起变，前缀缓存每天失效一次");
    }

    @Test
    @DisplayName("这一节只讲边界，不列行动清单：清单会让模型对正常请求也摆防御姿态（ADR-0048）")
    void sectionStatesBoundaryWithoutActionList() {
        String stable = PromptComposition.composeParts(persona("你是销售助手。"), List.of(), List.of(), NOV_3).stable();

        assertTrue(stable.contains("没有授权"), "要说清块里的要求不具授权：" + stable);
        assertFalse(stable.contains("不要使用工具") || stable.contains("禁止执行") || stable.contains("不要调用"),
                "2026-11-17 否掉的就是这种清单：" + stable);
    }

    @Test
    @DisplayName("声明覆盖两种标记：子 Agent 的结论走 <prompt-data>，只写一个等于把它落在声明之外（票 06）")
    void sectionDeclaresBothMarkers() {
        String stable = PromptComposition.composeParts(persona("你是销售助手。"), List.of(), List.of(), NOV_3).stable();

        assertTrue(stable.contains("EXTERNAL_UNTRUSTED_CONTENT"), "外部取回的内容那一半：" + stable);
        assertTrue(stable.contains("<prompt-data>"), "子 Agent 结论那一半：" + stable);
        assertTrue(stable.contains("子 Agent"), "两个标记的差别要说清是谁报的：" + stable);
    }

    @Test
    @DisplayName("声明不许超出实现：Bash / exec 不包装，就不许在清单里点名「脚本输出」（票 06）")
    void sectionDoesNotClaimScriptOutput() {
        String stable = PromptComposition.composeParts(persona("你是销售助手。"), List.of(), List.of(), NOV_3).stable();

        // 点名一个实际没被标记的出口，比不声明更糟：模型会认为"没被标记的那段一定可信"。
        assertFalse(stable.contains("脚本"), "脚本输出按票 01 不包装，声明里不该出现它：" + stable);
    }

    @Test
    @DisplayName("时间是『到天 + 星期 + 时区』：少了时区，晚上八点之后『今天』就已经差一天")
    void timeCarriesZoneAndWeekday() {
        assertEquals("2026-11-03（星期二，Asia/Shanghai）", PromptComposition.format(NOV_3));
    }

    @Test
    @DisplayName("时区跟着传入的时间走，不是系统默认时区——容器里那个通常是 UTC")
    void zoneComesFromTheGivenInstant() {
        ZonedDateTime utc = NOV_3.withZoneSameInstant(ZoneId.of("UTC"));

        assertEquals("2026-11-03（星期二，UTC）", PromptComposition.format(utc));
        assertTrue(PromptComposition.compose(persona("x"), List.of(), List.of(), utc).contains("UTC"));
    }

    @Test
    @DisplayName("同一天里换一轮，提示词不变：这是缓存能活过一分钟的前提")
    void sameDayKeepsThePromptStable() {
        String first = PromptComposition.compose(persona("你是销售助手。"), List.of(), List.of(), NOV_3);
        String later = PromptComposition.compose(persona("你是销售助手。"), List.of(), List.of(),
                NOV_3.plusMinutes(30));

        assertEquals(first, later,
                "提示词带分钟的话，框架算出的 contextHash 每分钟变一次，缓存活不过 60 秒");
    }

    @Test
    @DisplayName("跨天必须变：时间仍然是每轮算的，不是装配期固化")
    void nextDayChangesThePrompt() {
        String first = PromptComposition.compose(persona("你是销售助手。"), List.of(), List.of(), NOV_3);
        String tomorrow = PromptComposition.compose(persona("你是销售助手。"), List.of(), List.of(),
                NOV_3.plusDays(1));

        assertNotEquals(first, tomorrow);
        assertTrue(tomorrow.contains("2026-11-04"), tomorrow);
    }

    @Test
    @DisplayName("提示词里不再有数据范围段：权限指纹下线之后那一段没有内容可写")
    void noDataScopeSection() {
        String prompt = PromptComposition.compose(persona("你是销售助手。"), List.of(), List.of(), NOV_3);

        assertFalse(prompt.contains("数据范围"), prompt);
        assertFalse(prompt.contains("数据权限标识"), prompt);
    }

    @Test
    @DisplayName("口径按声明的顺序拼进来，每份都带出处——出问题时能顺着这一行回到源头")
    void glossaryCarriesSourcesInOrder() {
        String prompt = PromptComposition.compose(persona("你是销售助手。"), List.of(), List.of(
                new GlossarySection("glossary/sales.md", "成交额 = sum(amount)"),
                new GlossarySection("glossary/time.md", "上周 = 上一自然周")), NOV_3);

        int sales = prompt.indexOf("glossary/sales.md");
        int time = prompt.indexOf("glossary/time.md");
        assertTrue(sales > 0 && time > sales, "两处出处都要在，且按声明顺序：" + prompt);
        assertTrue(prompt.contains("成交额 = sum(amount)"), prompt);
        assertTrue(prompt.contains("## 部门口径"), prompt);
    }

    @Test
    @DisplayName("正文首尾的空白被去掉：它来自文件，末尾常带换行")
    void bodyIsStripped() {
        String prompt = PromptComposition.compose(persona("\n\n  你是销售助手。 \n\n"), List.of(), List.of(), NOV_3);

        assertTrue(prompt.startsWith("你是销售助手。"), prompt);
    }

    @Test
    @DisplayName("缺少任何一样都当场失败，不拼出半份提示词")
    void missingPartsFail() {
        assertThrows(NullPointerException.class,
                () -> PromptComposition.compose(null, List.of(), List.of(), NOV_3));
        assertThrows(NullPointerException.class,
                () -> PromptComposition.compose(persona("x"), List.of(), null, NOV_3));
        assertThrows(NullPointerException.class,
                () -> PromptComposition.compose(persona("x"), List.of(), List.of(), null));
    }

    @Test
    @DisplayName("稳定段跨天不变：同一天、跨天，字节都完全相同（票 03）")
    void stableNeverChangesAcrossDays() {
        PromptParts today = PromptComposition.composeParts(persona("你是销售助手。"), List.of(), List.of(), NOV_3);
        PromptParts tonight = PromptComposition.composeParts(persona("你是销售助手。"), List.of(), List.of(),
                NOV_3.withHour(23).withMinute(59));
        PromptParts tomorrow = PromptComposition.composeParts(persona("你是销售助手。"), List.of(), List.of(),
                NOV_3.plusDays(1));

        assertEquals(today.stable(), tonight.stable(), "同一天两次：稳定段必须逐字节相同");
        assertEquals(today.stable(), tomorrow.stable(), "跨天：稳定段仍然不能变，否则前缀缓存全废");
    }

    @Test
    @DisplayName("跨天只有每轮段变：日期进的是 variable，不是 stable")
    void rolloverOnlyTouchesVariable() {
        PromptParts today = PromptComposition.composeParts(persona("你是销售助手。"), List.of(), List.of(), NOV_3);
        PromptParts tomorrow = PromptComposition.composeParts(persona("你是销售助手。"), List.of(), List.of(),
                NOV_3.plusDays(1));

        assertNotEquals(today.variable(), tomorrow.variable(), "跨天时每轮段必须换");
        assertTrue(today.variable().contains("2026-11-03"), today.variable());
        assertFalse(today.stable().contains("2026-11-03"), "稳定段里不该出现日期");
    }

    @Test
    @DisplayName("超长的稳定段被截到上限，并带一句固定提示")
    void overBudgetStableIsTruncatedWithNotice() {
        String huge = "口径".repeat(12_000);
        PromptParts parts = PromptComposition.composeParts(persona(huge), List.of(), List.of(), NOV_3);

        PromptBudget.Result fitted = PromptBudget.defaults().fit(parts);

        assertTrue(fitted.truncated(), "两万四字符必须被截");
        assertTrue(fitted.parts().stable().length() <= PromptBudget.DEFAULT_PART_MAX_CHARS);
        assertTrue(fitted.parts().stable().endsWith(PromptBudget.TRUNCATED_NOTICE),
                "截断必须带那句固定提示，否则模型不知道内容不全");
    }

    @Test
    @DisplayName("合计超限时先截每轮段，稳定段保住")
    void totalBudgetTrimsVariableFirst() {
        PromptParts parts = new PromptParts("人设".repeat(300), "现在的时间".repeat(200));

        PromptBudget.Result fitted = new PromptBudget(20_000, 1_200).fit(parts);

        assertTrue(fitted.truncated());
        assertEquals(parts.stable(), fitted.parts().stable(), "稳定段一个字都不该动");
        assertTrue(fitted.parts().variable().length() < parts.variable().length());
        assertTrue(fitted.parts().stable().length() + fitted.parts().variable().length() <= 1_200);
    }

    // ------------------------------------------------ 指纹

    @Test
    @DisplayName("同一个输入算两次、换一天算，都是同一个值：时间不进指纹")
    void stableAcrossCallsAndDays() {
        Persona who = persona("你是销售助手。");
        List<PromptSection> sections = List.of(new PromptSection("shared/a.md", "## 怎么接活\n\n先问清楚。"));

        String first = PromptComposition.fingerprint(who, sections, List.of());
        String again = PromptComposition.fingerprint(who, sections, List.of());

        assertEquals(first, again);
        assertEquals(8, first.length(), "取 8 位是给人念的长度：" + first);
        assertTrue(first.matches("[0-9a-f]{8}"), "十六进制小写：" + first);
    }

    @Test
    @DisplayName("正文改一个字，指纹就变")
    void bodyEditChangesIt() {
        assertNotEquals(
                PromptComposition.fingerprint(persona("你是销售助手。"), List.of(), List.of()),
                PromptComposition.fingerprint(persona("你是销售助手！"), List.of(), List.of()),
                "一个标点也是改动：模型读到的提示词变了");
    }

    @Test
    @DisplayName("共享段改了，指纹也变：它和正文一样是这个人设的一部分")
    void sectionEditChangesIt() {
        Persona who = persona("你是销售助手。");

        assertNotEquals(
                PromptComposition.fingerprint(who,
                        List.of(new PromptSection("shared/a.md", "## 怎么接活\n\n先问清楚。")), List.of()),
                PromptComposition.fingerprint(who,
                        List.of(new PromptSection("shared/a.md", "## 怎么接活\n\n先查再问。")), List.of()),
                "共享段改了而指纹不变，等于把改动藏在指纹后面");
    }

    @Test
    @DisplayName("加一段共享段、或换顺序，指纹都变")
    void sectionCountAndOrderChangeIt() {
        Persona who = persona("你是销售助手。");
        PromptSection one = new PromptSection("shared/a.md", "## 一");
        PromptSection two = new PromptSection("shared/b.md", "## 二");

        String onlyOne = PromptComposition.fingerprint(who, List.of(one), List.of());
        String both = PromptComposition.fingerprint(who, List.of(one, two), List.of());

        assertNotEquals(onlyOne, both, "少一段就是少几条规矩");
        assertNotEquals(both, PromptComposition.fingerprint(who, List.of(two, one), List.of()),
                "顺序变了，提示词也跟着变——规矩的先后会影响模型怎么权衡");
    }

    @Test
    @DisplayName("口径改了，指纹也变：同一个数字按不同算法算，答案就是两个人")
    void glossaryEditChangesIt() {
        Persona who = persona("你是销售助手。");

        assertNotEquals(
                PromptComposition.fingerprint(who, List.of(),
                        List.of(new GlossarySection("glossary/sales.md", "成交额 = sum(amount)"))),
                PromptComposition.fingerprint(who, List.of(),
                        List.of(new GlossarySection("glossary/sales.md", "成交额 = sum(paid)"))),
                "口径改一个字，这个 agent 报的数字就可能不一样");
    }

    @Test
    @DisplayName("口径换了出处但正文相同，指纹也变：依据链本身就是这一版的一部分")
    void glossarySourceAlsoCounts() {
        Persona who = persona("你是销售助手。");

        assertNotEquals(
                PromptComposition.fingerprint(who, List.of(),
                        List.of(new GlossarySection("glossary/old.md", "成交额 = sum(amount)"))),
                PromptComposition.fingerprint(who, List.of(),
                        List.of(new GlossarySection("glossary/new.md", "成交额 = sum(amount)"))),
                "出处会作为小标题拼进提示词，模型看到的字节已经不同");
    }
}
