package io.github.claw4j.example.sales;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 退款事实查询（演示 D 场用）。
 *
 * <p>这一组盯的是"模型拿到的是不是事实"：状态名不能被改写、金额不能丢精度、读不到文件要给人话。
 * 数字错了，后面整场戏的判据就都跟着错。
 */
class RefundToolsTest {

    private static final String HEADER = "order_id,city,amount,status,refunded_at\n";

    @Test
    @DisplayName("按状态分组：两种状态各多少条、各多少钱")
    void groupsByStatus(@TempDir Path dir) throws IOException {
        Path file = write(dir, """
                R-1,华东,100.00,refunded,2026-11-01
                R-2,华南,200.50,refunded,2026-11-02
                R-3,华北,300.00,red-flushed,2026-11-03
                """);

        String table = new RefundTools(file).refundStatusBreakdown("2026-11");

        assertThat(table).as("三个数都要在：总条数、各状态的条数、各状态的钱")
                .contains("共 3 条")
                .contains("refunded")
                .contains("red-flushed")
                .contains("2 条")
                .contains("300.50");
    }

    @Test
    @DisplayName("状态名原样返回，不做归一化")
    void keepsStatusVerbatim(@TempDir Path dir) throws IOException {
        Path file = write(dir, """
                R-1,华东,100.00,red-flushed,2026-11-01
                """);

        String table = new RefundTools(file).refundStatusBreakdown("2026-11");

        assertThat(table).as("口径讨论里大家说的就是库里那个值，改写法只会多一次「这俩是同一个吗」")
                .contains("red-flushed")
                .doesNotContain("RED_FLUSHED")
                .doesNotContain("red_flushed");
    }

    @Test
    @DisplayName("读不到文件时返回一句人话，不抛异常")
    void missingFileIsTextNotException(@TempDir Path dir) {
        String answer = new RefundTools(dir.resolve("没有这个文件.csv")).refundStatusBreakdown("2026-11");

        assertThat(answer).as("抛出去会被框架包成模型看不懂的东西，它需要的是「为什么没有、下一步干什么」")
                .contains("读不到退款明细文件");
    }

    private static Path write(Path dir, String rows) throws IOException {
        Path file = dir.resolve("refunds.csv");
        Files.writeString(file, HEADER + rows, StandardCharsets.UTF_8);
        return file;
    }
}
