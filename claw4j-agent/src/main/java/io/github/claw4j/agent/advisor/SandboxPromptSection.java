package io.github.claw4j.agent.advisor;

import io.github.claw4j.exec.ExecProperties;
import io.github.claw4j.exec.sandbox.SandboxProperties;
import io.github.claw4j.persona.PromptSection;

import java.util.Optional;

/**
 * 沙箱开着的时候，告诉模型它在容器里的哪儿。
 *
 * <p>没有这一句，模型会把从文件工具里学到的宿主路径原样写进命令，那条命令在容器里必然
 * {@code No such file or directory}——而失败信息看起来像"脚本写错了"，它就会去改脚本，改十遍也改不对。
 *
 * <p><b>只说这一层能确定的事</b>：容器的工作目录、哪些工具不经容器、宿主路径在容器里不存在。
 * 具体哪个宿主目录被挂进来、哪些命令在白名单里，都是部署的取值，从配置读，不写在这里——
 * 写死之后换一个部署就是假事实。
 *
 * <p><b>为什么不是写死在 {@code house-rules.md} 里：</b>这段话只在沙箱开着时成立。写死之后，
 * 关掉沙箱的部署里模型也会被告知"你在容器里"，于是它去容器路径找本来就该在宿主上的文件。
 * 所以它按配置生成，不进人设文件。
 *
 * <p><b>为什么只披露、不改写命令：</b>OpenClaw 的做法是把路径语义统一到容器视角（文件工具以沙盒根为基准、
 * 技能物化到容器里的技能目录）。我们这一版先让模型知道边界在哪；工具返回的路径怎么统一是另一件事。
 * 字符串替换命令里的路径那条路不走——它会把引号里的内容一起改掉，还会把"模型不懂自己所在的环境"盖住。
 *
 * <p>注意它会进人设指纹：开着沙箱和关着沙箱是两份不同的提示词，指纹本来就该不同。
 */
public final class SandboxPromptSection {

    /**
     * 出处标记。它不进提示词，只在拼装出错与指纹计算里用来指认这一段从哪来——
     * 它不是文件，所以用一个能一眼看出是运行时生成的前缀。
     */
    static final String SOURCE = "runtime/sandbox-container";

    /**
     * 正文：两边各看到什么。
     *
     * <p><b>必须分开写。</b>只说"都用容器路径"是错的：{@code Read}/{@code Glob} 是宿主的工具，
     * 拿容器路径去读会失败，模型于是退回 {@code ls} 试探，一次勘察换一次审批。
     *
     * <p>不写"容器里没有网络"这类没验过的话：默认的 docker 后端网络是通的，写进去就是假事实。
     */
    static final String TEXT = """
            **命令跑在隔离容器里；文件工具不进容器，但看的是同一份文件。**
            `Read`、`Glob`、`Write`、`Edit` 的工作目录就是容器里的 `%s`。
            两边用同一条相对路径即可（都相对工作区根）；`Bash` 里写 `%s/…` 也指同一处。
            `Glob` 打出来的是宿主绝对路径，要放进命令时把工作区那一层前缀换成 `%s`。
            `Bash` 里给宿主绝对路径找不到；文件工具给容器前缀也找不到。两边别混。
            容器里没有宿主的私钥目录，也没有宿主装过的软件；缺什么先说明再装，装完随容器一起消失。"""
            .formatted(SandboxProperties.CONTAINER_WORKDIR, SandboxProperties.CONTAINER_WORKDIR,
                    SandboxProperties.CONTAINER_WORKDIR);

    /**
     * 白名单的形状。只在 {@link ExecProperties.Security#ALLOWLIST} 下拼进来。
     *
     * <p>照 {@code ExecPolicy#permits} 的实际判定：整条命令行里出现控制符就不算命中，引号里的也算。
     * 不披露它，模型会把"看一眼目录再读一个文件"写成一条，于是一次勘察换来一次审批。
     */
    static final String ALLOWLIST_SHAPE = """
            **命令要过白名单**：白名单按整条命令行匹配，含 `;`、`|`、`&&`、`>` 的整条命令不算命中，引号里的也算。
            一条命令只做一件事，要多步就分几次调用。""";

    private SandboxPromptSection() {
    }

    /**
     * 沙箱开着就给一段，关着就什么都不给。
     *
     * @param sandbox 沙箱配置，可为 null（没有这份配置的部署等于没开）
     * @param exec    执行配置，可为 null；只用来判断要不要披露白名单的形状
     * @return 要拼进提示词的那一段；没开沙箱时为空
     */
    public static Optional<PromptSection> of(SandboxProperties sandbox, ExecProperties exec) {
        if (sandbox == null || !sandbox.containerized()) {
            return Optional.empty();
        }
        return Optional.of(new PromptSection(SOURCE, text(exec)));
    }

    /**
     * 拼正文。
     *
     * <p>判的是<b>生效的</b>那一档（{@link ExecProperties#settings()} 会把 {@code mode} 预设展开成三段），
     * 不是 yml 里写了什么——只配了 {@code mode: allowlist} 的部署，{@code security} 字段本身是空的。
     *
     * @param exec 执行配置，可为 null
     * @return 正文；只在白名单生效时多一段白名单的形状
     */
    static String text(ExecProperties exec) {
        boolean allowlist = exec != null
                && exec.settings().security() == ExecProperties.Security.ALLOWLIST;
        return allowlist ? TEXT + "\n" + ALLOWLIST_SHAPE : TEXT;
    }
}
