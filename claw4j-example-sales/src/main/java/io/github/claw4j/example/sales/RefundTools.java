package io.github.claw4j.example.sales;

import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 退款明细的事实查询：按状态分组，给条数与金额。
 *
 * <p>为什么这是一个工具而不是让模型跑脚本：汇总是**对账的事实来源**，它该只读、该有审计、
 * 该在工具清单里被看见，而不该依赖"模型会不会写对一段 python"。脚本的用途是别处——一次性、
 * 跨源、要算中间过程的活（见技能 {@code reconcile-triage}）。
 *
 * <p><b>演示适配器</b>：这里读的是 {@code examples/demo/reconcile/refunds-2026-11.csv}，
 * 真实部署这一步该查库（同一张表、同一条 group by）。没有抽一层 {@code RefundSource} 接口，
 * 是因为现在只有一个实现——多一个没人换的实现只是多一处要读的代码。
 *
 * <p>状态名原样返回，不归一化（{@code red-flushed} 不写成 {@code RED_FLUSHED}）：口径讨论里
 * 大家嘴里说的就是库里那个值，改一次写法就要多解释一次"这俩是同一个东西吗"。
 *
 * <p>失败返回一句话而不是抛异常：抛出去会被框架包成模型看不懂的东西，而它需要的是
 * "为什么没有数据、下一步该干什么"。
 */
public class RefundTools {

    /** 演示用的明细文件。相对路径按启动目录解析（从仓库根起）。 */
    public static final Path DEFAULT_FILE = Path.of("examples/demo/reconcile/refunds-2026-11.csv");

    private static final String DESCRIPTION = """
            查某个月的退款明细按状态分组的条数与金额。只读，返回一张小表。
            用它回答「这个月退了多少单」「有几种状态、各多少」这类事实问题；
            不要用 Bash 去数文件——那是同一个数，但工具这条路有审计、不用审批。
            金额单位是元，两位小数。
            """;

    private final Path file;

    /**
     * @param file 明细文件；为 null 时用 {@link #DEFAULT_FILE}
     */
    public RefundTools(Path file) {
        this.file = file == null ? DEFAULT_FILE : file;
    }

    /**
     * 按状态分组。
     *
     * @param month 月份，形如 {@code 2026-11}。只用来在回答里点名，不参与过滤——
     *              演示文件本身就是一个月的数据，按它过滤反而会让"文件放错月份"变成静默的空结果
     * @return 一张按状态排的文本表；读不到文件时是一句说明
     */
    @Tool(name = "refundStatusBreakdown", description = DESCRIPTION)
    public String refundStatusBreakdown(
            @ToolParam(description = "月份，形如 2026-11") String month) {

        List<String> lines;
        try {
            lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return "读不到退款明细文件（" + file + "）：" + e.getMessage()
                    + "。先确认演示数据在仓库里，别改用别的路径去猜。";
        }
        if (lines.size() < 2) {
            return "退款明细是空的（" + file + "），这一题没有数据可查。";
        }

        // 列顺序：order_id,city,amount,status,refunded_at —— 按表头定位，不写死下标。
        List<String> header = List.of(lines.getFirst().split(","));
        int statusAt = header.indexOf("status");
        int amountAt = header.indexOf("amount");
        if (statusAt < 0 || amountAt < 0) {
            return "退款明细的列对不上（需要 status 与 amount 两列），当前表头是：" + header;
        }

        Map<String, long[]> counts = new LinkedHashMap<>();
        Map<String, BigDecimal> amounts = new LinkedHashMap<>();
        for (String line : lines.subList(1, lines.size())) {
            String[] cells = line.split(",");
            if (cells.length <= Math.max(statusAt, amountAt)) {
                continue;
            }
            String status = cells[statusAt].strip();
            counts.computeIfAbsent(status, key -> new long[1])[0]++;
            amounts.merge(status, new BigDecimal(cells[amountAt].strip()), BigDecimal::add);
        }
        if (counts.isEmpty()) {
            return "退款明细里一条记录都没读出来（" + file + "），先看文件格式。";
        }

        StringBuilder table = new StringBuilder();
        table.append(month == null || month.isBlank() ? "" : month + " ")
                .append("退款明细共 ").append(counts.values().stream().mapToLong(c -> c[0]).sum())
                .append(" 条，按状态分组：\n");
        for (Map.Entry<String, long[]> entry : counts.entrySet()) {
            String status = entry.getKey();
            table.append(String.format("  %-12s %4d 条  %12s 元%n",
                    status, entry.getValue()[0], amounts.get(status).toPlainString()));
        }
        return table.toString();
    }
}
