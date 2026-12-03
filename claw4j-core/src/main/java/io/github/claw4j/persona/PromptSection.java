package io.github.claw4j.persona;

import java.util.Objects;

/**
 * 一段通用规矩：接在正文后面的那一块。
 *
 * <p>与 {@link GlossarySection} 的区别不在形状，在落点：口径是"外来的资料"，拼进去要带一行出处，
 * 模型据此能指出依据；这一段是这个人设**自己的规矩**，只是几个 agent 共用一份文件，所以拼进去时
 * 不标出处——给模型看一行"本节出自 shared/working-style.md"只会让它把注意力放到文件上。
 *
 * <p>{@code source} 仍然要留：它不进提示词，只进错误消息与指纹的输入。人设引用的文件读不到时，
 * 报错要能指出是哪一份，否则"少了一条规矩"这件事只能靠逐份文件比对 — 而那正是没人会做的事。
 *
 * @param source 出处：文件路径（相对人设目录）或人设里写的绝对路径。只用于排错，不拼进提示词
 * @param text   这一段的正文
 */
public record PromptSection(String source, String text) {

    public PromptSection {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(text, "text");
        if (source.isBlank()) {
            throw new IllegalArgumentException("共享段必须能指出出处，source 不能为空。");
        }
        if (text.isBlank()) {
            throw new IllegalArgumentException("共享段 " + source + " 是空的："
                    + "空文件拼进去等于什么都没有，而它不会报错——只会让这个人设少几条规矩。");
        }
    }
}
