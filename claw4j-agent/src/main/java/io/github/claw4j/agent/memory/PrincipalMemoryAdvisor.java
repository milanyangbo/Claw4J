package io.github.claw4j.agent.memory;

import io.github.claw4j.agent.advisor.AdvisorOrder;
import io.github.claw4j.domain.ContextKeys;
import io.github.claw4j.domain.principal.Principal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springaicommunity.agent.advisors.AutoMemoryToolsAdvisor;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.api.AdvisorChain;
import org.springframework.ai.chat.client.advisor.api.BaseAdvisor;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * 长期记忆：把库的 {@link AutoMemoryToolsAdvisor} 按人分发，并把记忆索引直接注入提示词。
 *
 * <p>库那一份把"记什么、什么时候记"全交给模型，缺的只有一件：记忆根目录是构建期一个固定字符串，
 * 而本仓每一次请求都带着身份。多用户共用一个目录的后果是甲的偏好出现在乙的提示词里，所以这里按
 * {@code userId} 取一份为那个人建好的 advisor 实例。
 *
 * <p>不自己写那 6 个工具：库的工具有路径逃逸校验、两段式写入与 front matter 约定，重写一遍只是把
 * 这些坑再踩一次，而且会漂。
 *
 * <p>读索引不该是一次工具调用：库的设计是让模型先调 {@code MemoryView} 读 {@code MEMORY.md}，于是
 * 每个会话的第一个动作都是白花一轮往返。照 OpenClaw 把索引直接注入，只有"可能用不上的"历史日志才
 * 靠检索。截断到 {@link #MAX_INDEX_CHARS} 字符，末尾注明全文用 {@code MemoryView} 读。
 *
 * <p>注入的工具要登记：对比转发前后的工具名集合，差集写进 {@link ContextKeys#INJECTED_TOOLS}，
 * 不硬编码名字，库升级换名也不会静默失效。
 *
 * <p>没有身份就不注入，也不 fallback 到公共目录或临时目录：记忆是跨会话的持久状态，写错地方的代价
 * 比"这一轮没有记忆"大得多——失败姿势必须是"什么都没发生"。
 *
 * <p>它不在策略管线里：注入发生在 prompt 层，{@code toolsBySender}、沙箱与画像过滤都管不到那 6 个
 * 工具。要管得住，得先让请求上下文带上"本轮允许的工具名"，再改成求交集。
 */
public final class PrincipalMemoryAdvisor implements BaseAdvisor {

    private static final Logger log = LoggerFactory.getLogger(PrincipalMemoryAdvisor.class);

    /** 换掉库那份"先用 MemoryView 读索引"的说明书：索引已经注入，读的动作不再需要。 */
    private static final Resource SYSTEM_PROMPT =
            new ClassPathResource("prompt/MEMORY_SYSTEM_PROMPT.md");

        /** 注入的索引上限（字符）。 */
    private static final int MAX_INDEX_CHARS = 6000;

    /** 索引文件名。库的约定，改这里等于改它的提示词。 */
    private static final String INDEX_FILE = "MEMORY.md";

    private static final String EMPTY_INDEX = "（还没有任何记忆，这是第一次对话。）";

    private final Path root;

        /** 每人一份 advisor 实例。 */
    private final Map<String, AutoMemoryToolsAdvisor> advisors = new ConcurrentHashMap<>();

    /**
     * @param root 记忆根目录，每个人在它下面一个子目录
     */
    public PrincipalMemoryAdvisor(Path root) {
        this.root = Objects.requireNonNull(root, "root").toAbsolutePath().normalize();
    }

    @Override
    public ChatClientRequest before(ChatClientRequest request, AdvisorChain chain) {
        Object value = request.context() == null ? null : request.context().get(ContextKeys.PRINCIPAL);
        if (!(value instanceof Principal principal)) {
            return request;
        }
        Set<String> before = toolNamesOf(request);
        ChatClientRequest delegated = advisorFor(principal).before(request, chain);
        registerInjected(delegated, before);
        return withIndex(delegated, directoryOf(principal.userId()));
    }

    @Override
    public ChatClientResponse after(ChatClientResponse response, AdvisorChain chain) {
        // 记忆的落盘由模型在那一轮里自己调工具完成（库的设计），收尾这一步没有可做的事。
        return response;
    }

    @Override
    public int getOrder() {
        return AdvisorOrder.PRINCIPAL_MEMORY;
    }

    /**
     * 这个人的记忆目录。
     *
     * @param userId 通道侧的用户标识
     * @return 根目录下的一个子目录（不保证已存在，第一次写入时由库创建）
     */
    Path directoryOf(String userId) {
        return MemoryDirectories.under(root, userId);
    }

    /**
     * 把这个人的 {@code MEMORY.md} 追加到系统提示尾部。
     *
     * <p>每轮读一次文件而不是缓存：索引很小（通常几 KB），一次本地读比"缓存失效策略写错导致
     * 模型看到上一版记忆"便宜得多。读失败按"没有记忆"处理并告警——记忆读不到不该让这一轮答不出来。
     *
     * <p><b>{@code augmentSystemMessage(String)} 是整段替换，不是追加</b>（Spring AI {@code Prompt}:252
     * 走的是 {@code systemMessage.mutate().text(newSystemText)}）。所以必须把现有正文自己拼回来——
     * 少拼这一下，人设和上面那段记忆说明会被整段覆盖掉，模型拿到的是一个只剩索引的系统提示
     * （票 33 复跑时被 {@code SessionMemoryTest} 钉住的，就是这一处）。
     *
     * @param request   已经过库那份处理过的请求
     * @param directory 这个人的记忆目录
     * @return 带上索引的请求
     */
    private ChatClientRequest withIndex(ChatClientRequest request, Path directory) {
        String existing = request.prompt().getSystemMessage() == null
                ? "" : request.prompt().getSystemMessage().getText();
        return request.mutate()
                .prompt(request.prompt().augmentSystemMessage(
                        existing + "\n\n## MEMORY.md（本次已加载）\n\n" + indexText(directory)))
                .build();
    }

    private String indexText(Path directory) {
        Path index = directory.resolve(INDEX_FILE);
        if (!Files.isRegularFile(index)) {
            return EMPTY_INDEX;
        }
        try {
            String text = Files.readString(index).strip();
            if (text.isEmpty()) {
                return EMPTY_INDEX;
            }
            if (text.length() <= MAX_INDEX_CHARS) {
                return text;
            }
            return text.substring(0, MAX_INDEX_CHARS)
                    + "\n\n（已截断：索引共 " + text.length() + " 字符，这里只放了前 "
                    + MAX_INDEX_CHARS + "。全文用 MemoryView 读 " + INDEX_FILE + "。）";
        } catch (IOException e) {
            log.warn("长期记忆：读不了 {}（{}），这一轮按没有记忆处理。", index, e.toString());
            return "（这一轮读不到记忆索引，需要时用 MemoryView 试一次。）";
        }
    }

        /** 把这一轮注入的工具名登记进上下文，披露层每轮照着并回清单。 */
    private void registerInjected(ChatClientRequest request, Set<String> before) {
        if (request.context() == null) {
            return;
        }
        Set<String> injected = toolNamesOf(request).stream()
                .filter(name -> !before.contains(name))
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (injected.isEmpty()) {
            return;
        }
        if (request.context().get(ContextKeys.INJECTED_TOOLS) instanceof Collection<?> existing) {
            existing.forEach(name -> injected.add(String.valueOf(name)));
        }
        request.context().put(ContextKeys.INJECTED_TOOLS, List.copyOf(injected));
        log.debug("长期记忆：这一轮注入的工具 {}", injected);
    }

    private static Set<String> toolNamesOf(ChatClientRequest request) {
        if (!(request.prompt().getOptions() instanceof ToolCallingChatOptions options)
                || options.getToolCallbacks() == null) {
            return Set.of();
        }
        return options.getToolCallbacks().stream()
                .map(callback -> callback.getToolDefinition().name())
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private AutoMemoryToolsAdvisor advisorFor(Principal principal) {
        return advisors.computeIfAbsent(principal.userId(), userId -> {
            Path directory = directoryOf(userId);
            log.debug("长期记忆：用户 {} 的记忆目录是 {}", userId, directory);
            return AutoMemoryToolsAdvisor.builder()
                    // 外面这层才是链上的位置；库那份的 order 只在它自己进链时才用得到，
                    // 传同一个值是为了"从这里看过去只有一个位置"。
                    .order(AdvisorOrder.PRINCIPAL_MEMORY)
                    .memoriesRootDirectory(directory.toString())
                    .memorySystemPrompt(SYSTEM_PROMPT)
                    .build();
        });
    }
}
