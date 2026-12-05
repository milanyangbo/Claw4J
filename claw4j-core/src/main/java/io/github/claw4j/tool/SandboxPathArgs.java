package io.github.claw4j.tool;

import io.github.claw4j.exec.sandbox.SandboxProperties;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.json.JsonParser;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.util.Objects;
import java.util.Set;

/**
 * 把容器前缀从文件工具的路径参数上剥掉。
 *
 * <p><b>为什么需要它。</b>同一份工作区有两个视角：{@code Bash} 看到的是容器里的
 * {@code /workspace}，文件工具看到的是宿主上的那个目录。模型在一条命令里刚用过
 * {@code /workspace/demo/x.csv}，下一句就会把同一个前缀写进 {@code Write} 的 {@code filePath}——
 * 文件工具按宿主解析，那是一个不存在的绝对路径，回它一句 {@code Path is outside the allowed
 * directories}，它换个写法再试一次，还是错的（2026-12-05 实测：两次 {@code Write} 都被拒，
 * 随后它改去重跑脚本，"写说明"这一步整段消失）。
 *
 * <p><b>为什么是剥前缀而不是加允许目录。</b>把 {@code /workspace} 加进允许目录，等于让宿主上真有一个
 * {@code /workspace}——那是另一处写入点。剥掉之后，{@code /workspace/demo/x.csv} 就是工作区里的
 * {@code demo/x.csv}，两个视角落到同一份文件上，与 OpenClaw「文件工具以沙盒根为基准」是同一个口径。
 *
 * <p><b>只改路径键。</b>{@code filePath} / {@code path} / {@code paths} 三个键的字符串值；
 * {@code content}、{@code old_string} 这些正文里的 {@code /workspace/…} 一个字都不动——
 * 那多半是文档里贴的命令，改了就变成另一个东西。
 *
 * <p>解析用 Spring AI 自带的那份 {@link JsonParser}（Jackson 3，随框架一起来），不额外引依赖。
 */
public final class SandboxPathArgs implements ToolCallback {

    /** 会被改写的键。Glob 的 {@code pattern} 不在其中：它是通配符表达式，不是路径。 */
    private static final Set<String> PATH_KEYS = Set.of("filePath", "path", "paths");

    private final ToolCallback delegate;

    private final String prefix;

    private SandboxPathArgs(ToolCallback delegate, String prefix) {
        this.delegate = delegate;
        this.prefix = prefix;
    }

    /**
     * 包一层。
     *
     * @param delegate 被包的回调
     * @param containerized 沙箱是否真的把命令放进了容器；关着时原样返回
     * @return 包好（或原样）的回调
     */
    public static ToolCallback wrapping(ToolCallback delegate, boolean containerized) {
        Objects.requireNonNull(delegate, "delegate");
        return containerized
                ? new SandboxPathArgs(delegate, SandboxProperties.CONTAINER_WORKDIR)
                : delegate;
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return delegate.getToolDefinition();
    }

    @Override
    public String call(String toolInput) {
        return delegate.call(strip(toolInput));
    }

    /**
     * 把 JSON 参数里的容器前缀剥掉。
     *
     * <p>解析不了就原样交出去：参数不合法由工具自己报错，替它猜一个只会把错误信息推到更远的地方。
     *
     * @param toolInput 模型给的参数 JSON
     * @return 剥过前缀的参数 JSON
     */
    String strip(String toolInput) {
        if (toolInput == null || toolInput.isBlank() || !toolInput.contains(prefix)) {
            return toolInput;
        }
        JsonNode parsed;
        try {
            parsed = JsonParser.getJsonMapper().readTree(toolInput);
        }
        catch (RuntimeException broken) {
            return toolInput;
        }
        if (!(parsed instanceof ObjectNode root)) {
            return toolInput;
        }
        boolean changed = false;
        for (String key : PATH_KEYS) {
            JsonNode value = root.get(key);
            if (value instanceof StringNode text) {
                String stripped = stripOne(text.stringValue());
                if (!stripped.equals(text.stringValue())) {
                    root.put(key, stripped);
                    changed = true;
                }
            }
            else if (value instanceof ArrayNode array) {
                for (int i = 0; i < array.size(); i++) {
                    if (array.get(i) instanceof StringNode text) {
                        String stripped = stripOne(text.stringValue());
                        if (!stripped.equals(text.stringValue())) {
                            array.set(i, new StringNode(stripped));
                            changed = true;
                        }
                    }
                }
            }
        }
        return changed ? root.toString() : toolInput;
    }

    /**
     * 一条路径：等于前缀就是工作区根，前缀加斜杠就剥掉，其余原样。
     *
     * @param path 模型给的路径
     * @return 相对工作区的路径
     */
    private String stripOne(String path) {
        if (path.equals(prefix)) {
            return ".";
        }
        if (path.startsWith(prefix + "/")) {
            return path.substring(prefix.length() + 1);
        }
        return path;
    }
}
