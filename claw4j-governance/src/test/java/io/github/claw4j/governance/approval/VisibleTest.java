package io.github.claw4j.governance.approval;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 审批卡片那一行的清洗（票 07）。纯函数，不起容器。
 *
 * <p>为什么这几条值得单独一个类：它们判的是「看不见的字符不许进文案」，
 * 与审批流程怎么走无关。混进 {@code ApprovalFlowTest} 的话，一条字符类用例要等一个
 * Postgres 起来，而它一次库都不碰。
 */
class VisibleTest {

    @Test
    @DisplayName("方向控制符与零宽字符一个都不剩")
    void formatCharactersNeverSurvive() {
        // U+202E 把后面一段反向显示，U+2066/U+2069 是隔离符，U+200B/U+FEFF 是零宽。
        // 这五个在屏幕上要么不可见、要么改变读的顺序，而工具拿到的是真实字节。
        String raw = "rm -rf\u202E /tmp\u200B\u2066safe\u2069\uFEFF";

        assertThat(Visible.of(raw))
                .doesNotContain("\u202E")
                .doesNotContain("\u200B")
                .doesNotContain("\u2066")
                .doesNotContain("\u2069")
                .doesNotContain("\uFEFF")
                .as("剩下的就是行上真正看得到的那些字")
                .isEqualTo("rm -rf /tmpsafe");
    }

    @Test
    @DisplayName("换行与制表折成一个空格，卡片不会被参数撑成多行")
    void lineBreaksCollapseIntoOneSpace() {
        assertThat(Visible.of("  a\n\n\tb  \r\nc  "))
                .as("前导尾随空白去掉，中间连续空白压成一个")
                .isEqualTo("a b c");
    }
}
