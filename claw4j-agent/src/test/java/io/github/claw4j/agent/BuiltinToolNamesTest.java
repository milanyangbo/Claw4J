package io.github.claw4j.agent;

import io.github.claw4j.tool.BuiltinToolNames;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 三个定时任务工具名只在一处写成字面量（ADR-0055 第 4 条）。
 *
 * <p>为什么要扫源码而不是只断言相等：相等挡不住"有人把 {@code ScheduleTools.CREATE} 改回写死的
 * 字符串"——两边取值一样，{@code isEqualTo} 照样绿，而策略方那份清单已经开始认一个不再跟着改的
 * 名字。表现是子代理忽然能建定时任务，并且没有任何一行日志说原因。
 *
 * <p>判据是<b>字面量在全部 {@code src/main/java} 里只出现在 {@code BuiltinToolNames}</b>。
 * 这个写法抄的是 {@code BuildContractTest} 里「schema 字面量只许一处」，同一个道理。
 *
 * <p><b>{@code "TodoWrite"} 不扫</b>：{@code ToolGroups} 里那一处有明确裁决——清单里的名字
 * 就用字面量，不绑到 {@code @Tool(name = …)} 上，漂移由 {@code ToolProfile#select} 兜。
 * 把它也扫进来等于要求改那处，而那不是本票的事。
 */
class BuiltinToolNamesTest {

    private static final List<String> LITERALS = List.of("\"schedule_task\"",
            "\"list_schedules\"", "\"cancel_schedule\"");

    @Test
    @DisplayName("四个名字的取值就是契约里那四个")
    void theFourNamesKeepTheirValues() {
        assertThat(BuiltinToolNames.SCHEDULE_TASK).isEqualTo("schedule_task");
        assertThat(BuiltinToolNames.LIST_SCHEDULES).isEqualTo("list_schedules");
        assertThat(BuiltinToolNames.CANCEL_SCHEDULE).isEqualTo("cancel_schedule");
        assertThat(BuiltinToolNames.TODO).isEqualTo("TodoWrite");
    }

    @Test
    @DisplayName("这三个字面量在 main 源码里只有一处")
    void theLiteralsLiveInOnePlace() throws IOException {
        Path repository = Path.of("..").toRealPath();
        List<Path> sources = mainSources(repository);

        assertThat(sources).as("扫不到源码说明仓库根算错了，这条会假绿").isNotEmpty();

        for (String literal : LITERALS) {
            List<String> offenders = new ArrayList<>();
            for (Path file : sources) {
                if (file.getFileName().toString().equals("BuiltinToolNames.java")) {
                    continue;
                }
                if (Files.readString(file, StandardCharsets.UTF_8).contains(literal)) {
                    offenders.add(repository.relativize(file).toString());
                }
            }
            assertThat(offenders)
                    .as("%s 只该写在 BuiltinToolNames 里，别处一律引用常量", literal)
                    .isEmpty();
        }
    }

    private static List<Path> mainSources(Path repository) throws IOException {
        List<Path> sources = new ArrayList<>();
        try (Stream<Path> modules = Files.list(repository)) {
            List<Path> roots = modules
                    .filter(Files::isDirectory)
                    .filter(dir -> dir.getFileName().toString().startsWith("claw4j-"))
                    .map(dir -> dir.resolve("src/main/java"))
                    .filter(Files::isDirectory)
                    .toList();
            for (Path root : roots) {
                try (Stream<Path> walked = Files.walk(root)) {
                    walked.filter(path -> path.toString().endsWith(".java")).forEach(sources::add);
                }
            }
        }
        return sources;
    }
}
