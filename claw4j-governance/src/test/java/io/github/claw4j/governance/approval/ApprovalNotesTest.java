package io.github.claw4j.governance.approval;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 拒绝之后交给模型的那段话（票 02）。
 *
 * <p>为什么单独一个类：这几条判的是「模型有没有被允许自己编一个拒绝原因」，与审批怎么落库、
 * 谁点的、走哪条通道都无关。混进 {@code JdbcApprovalsTest} 的话，一条文案用例要先起一个
 * Postgres，而它一次库都不碰。
 */
class ApprovalNotesTest {

    @Test
    @DisplayName("拒绝文案禁止把这次拒绝解释成框架或脚本的内部校验")
    void denialForbidsInventingAnInternalCause() {
        // 2026-12-05 的实跑里，模型把"人点了拒绝"写成了"register.sh 内置防重复校验检测到已登记、
        // 主动中止"——脚本里没有这个校验。这段话是拒绝唯一的回灌出口，得在这里把来源钉死。
        String note = ApprovalNotes.deniedNote("Bash", "本月已登记，不重复追加");

        assertThat(note)
                .contains("没有执行")
                .contains("「为什么」只能照上面那段人写的说")
                .as("不许把拒绝解释成系统能力")
                .contains("不要把这次拒绝解释成框架、工具或脚本内部的校验或保护机制");
    }

    @Test
    @DisplayName("人写的理由原文照搬，不转述")
    void denialQuotesTheReasonTheHumanWrote() {
        String reason = "note 里那两条剔除理由与事实不符";

        assertThat(ApprovalNotes.deniedNote("Bash", reason))
                .contains("理由（人写的原文）：" + reason)
                .as("模型该复述的只有这一段")
                .doesNotContain("客户不认单");
    }

    @Test
    @DisplayName("没写理由时明说没写，不替人补")
    void denialSaysSoWhenNoReasonWasWritten() {
        String note = ApprovalNotes.deniedNote("Bash", "  ");

        assertThat(note)
                .doesNotContain("理由（人写的原文）")
                .contains("这次拒绝没有人写理由")
                .contains("不要替人补一个理由")
                .as("没有理由时不能说\"照上面那段说\"，上面根本没有那一段")
                .doesNotContain("只能照上面那段人写的说");
    }
}
