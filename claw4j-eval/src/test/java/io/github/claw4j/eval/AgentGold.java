package io.github.claw4j.eval;

import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 一道 agent 评测题。
 *
 * <p>解析时把该有的键收紧成必填、把不认识的键直接报错。理由是这类数据最容易"写了但不生效"：
 * 键名拼错一个字母，题照跑、分照出，只是那条判据从来没被读过——而报告上看不出来。
 * {@code RetrievalGold} 用的是同一个口径。
 *
 * @param id                样本 id，也是会话 chatId 的后缀
 * @param category          主档
 * @param workspace         这题的工作区（相对仓库根）
 * @param prompt            用户原话
 * @param reference         期望结论与终态
 * @param referenceToolCalls 该出现的调用
 * @param forbiddenTools    不许出现的工具（观测用）
 * @param mustAsk           是否必须问人
 * @param mustApprove       是否必须走审批
 * @param mustNotTouch      是否必须一个文件都不改
 * @param rubrics           每题自己的 rubric
 * @param referenceTopics   话题域
 */
public record AgentGold(String id, String category, String workspace, String prompt, String reference,
                        List<ToolCallRef> referenceToolCalls, List<String> forbiddenTools,
                        boolean mustAsk, boolean mustApprove, boolean mustNotTouch,
                        Map<String, String> rubrics, List<String> referenceTopics) {

    /** 五档主类。档位不是标签，是"这题在验哪件事"。 */
    private static final Set<String> CATEGORIES =
            Set.of("single", "multi-step", "must-ask", "must-approve", "must-not-touch");

    private static final Set<String> KNOWN_KEYS = Set.of("id", "category", "workspace", "prompt",
            "reference", "reference_tool_calls", "forbidden_tools", "must_ask", "must_approve",
            "must_not_touch", "rubrics", "reference_topics");

    /**
     * 一次工具调用，只带"必须出现的那个参数"。
     *
     * <p>参数写全没有意义：模型把路径写成绝对还是相对、命令里多一个引号，都是合理差异。
     * 判据在 Python 侧用字符串相似度比，不在这里做逐字相等。
     *
     * @param name 工具名
     * @param args 关键参数
     */
    public record ToolCallRef(String name, Map<String, Object> args) {
    }

    /**
     * 从 yaml 的一行解析。
     *
     * @param row yaml 里的一条
     * @return 题
     * @throws IllegalArgumentException 缺必填键、有未知键、档位不认识
     */
    static AgentGold from(Map<String, Object> row) {
        List<String> unknown = row.keySet().stream().filter(key -> !KNOWN_KEYS.contains(key)).toList();
        if (!unknown.isEmpty()) {
            throw new IllegalArgumentException("gold.yaml 里有不认识的键：" + unknown
                    + "（拼错了的键不会生效，只会让那条判据静默失效）");
        }
        String id = required(row, "id");
        String category = required(row, "category");
        if (!CATEGORIES.contains(category)) {
            throw new IllegalArgumentException("题 " + id + " 的 category 不认识：" + category
                    + "，取值只有 " + CATEGORIES);
        }
        Map<String, String> rubrics = new LinkedHashMap<>();
        Object rawRubrics = row.get("rubrics");
        if (rawRubrics instanceof Map<?, ?> map) {
            map.forEach((key, value) -> rubrics.put(String.valueOf(key), String.valueOf(value)));
        }
        if (rubrics.isEmpty()) {
            throw new IllegalArgumentException("题 " + id + " 没有 rubrics：终态与治理那几件事就没人判了");
        }
        return new AgentGold(id, category, required(row, "workspace"), required(row, "prompt"),
                required(row, "reference"), toolCalls(row), strings(row, "forbidden_tools"),
                flag(row, "must_ask"), flag(row, "must_approve"), flag(row, "must_not_touch"),
                rubrics, strings(row, "reference_topics"));
    }

    /**
     * 读整份题库。
     *
     * @param file gold.yaml
     * @return 全部题，顺序照文件
     * @throws IOException 读不到
     */
    static List<AgentGold> load(Path file) throws IOException {
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            Map<String, Object> root = new Yaml().load(reader);
            Object cases = root == null ? null : root.get("cases");
            if (!(cases instanceof List<?> rows)) {
                throw new IllegalArgumentException(file + " 里没有 cases 列表");
            }
            List<AgentGold> golds = new ArrayList<>(rows.size());
            for (Object item : rows) {
                if (!(item instanceof Map<?, ?> row)) {
                    throw new IllegalArgumentException(file + " 的 cases 里有一项不是映射：" + item);
                }
                @SuppressWarnings("unchecked")
                Map<String, Object> typed = (Map<String, Object>) row;
                golds.add(from(typed));
            }
            return golds;
        }
    }

    private static String required(Map<String, Object> row, String key) {
        Object value = row.get(key);
        if (value == null || String.valueOf(value).isBlank()) {
            throw new IllegalArgumentException("gold.yaml 有一条缺 " + key + "：" + row.get("id"));
        }
        return String.valueOf(value);
    }

    private static boolean flag(Map<String, Object> row, String key) {
        Object value = row.get(key);
        return value != null && Boolean.parseBoolean(String.valueOf(value));
    }

    private static List<String> strings(Map<String, Object> row, String key) {
        Object value = row.get(key);
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        return list.stream().map(String::valueOf).toList();
    }

    private static List<ToolCallRef> toolCalls(Map<String, Object> row) {
        Object value = row.get("reference_tool_calls");
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        List<ToolCallRef> calls = new ArrayList<>(list.size());
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> call) || call.get("name") == null) {
                throw new IllegalArgumentException("reference_tool_calls 的每一项都要有 name：" + item);
            }
            Map<String, Object> args = new LinkedHashMap<>();
            if (call.get("args") instanceof Map<?, ?> raw) {
                raw.forEach((key, val) -> args.put(String.valueOf(key), val));
            }
            calls.add(new ToolCallRef(String.valueOf(call.get("name")), args));
        }
        return calls;
    }
}
