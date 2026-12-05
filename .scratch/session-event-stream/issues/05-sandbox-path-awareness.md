# 05: 沙箱里让模型知道自己在 `/workspace`

**What to build:** 沙箱开着时，模型写出的命令必须是容器里点得到的路径。现在不是：它从 `Read` 的
结果里学会了宿主绝对路径，然后写出 `cd /Users/ethanbyang/projects/java/Claw4J/examples/demo/reconcile && awk …`，
那条命令在 `alpine:3` 里直接 `No such file or directory`。

它不是"统计那条命令"的问题：**整个"写代码 → 跑 → 改 → 再跑"的闭环都过不去**，因为第一步就会写出
宿主路径。票 04 的主线演示等这一条。

**裁决：** [ADR-0073](../../../docs/adr/0073-session-event-stream.md) 之外的一条（沙箱可用性），
落法与"提示词带什么"同源，动手前先把三种做法摆出来等人拍

**Blocked by:** —

**Status:** resolved

## 已经落了什么（2026-12-04，甲）

`SandboxPromptSection`（agent 模块）：`SandboxProperties#containerized()` 为真时给一段
`PromptSection`，内容三句——命令跑在隔离容器里、工作区挂载在 `/workspace`、宿主绝对路径在容器里不存在。
接在 `AgentAutoConfiguration#agentContextAdvisor` 里，**按配置生成，不写进 `house-rules.md`**：
那句话只在沙箱开着时成立，写死之后关掉沙箱的部署也会被告知"你在容器里"。

它会进人设指纹——开着和关着是两份不同的提示词，指纹本来就该不同。

用例：`SandboxPromptSectionTest#offGivesNothing`、`SandboxPromptSectionTest#onPutsContainerPathsIntoTheSystemPrompt`（2/2 绿）。

**乙（工具返回容器路径）还没做**：这才是 OpenClaw 的主路（它的 `read` 是 sandbox-rooted、
技能物化在 `/workspace/skills`）。只做甲有个明确的漏洞——模型从 `Read` 的结果里读到的仍是宿主路径，
下一句照样写 `cd /Users/…`。所以这一张票在乙落地之前不算完。

## 证据（2026-12-04 实跑）

`claw4j.tools.sandbox.mode=all` + `exec.host=sandbox` + `exec.workspace=examples/demo`，一轮真模型：

- 审计里 `Read` 成功三次（模型读到了文件，读的是**宿主**路径）；
- 随后 `Bash` 的审批记录：`目录：/workspace`，`命令：cd /Users/ethanbyang/projects/java/Claw4J/examples/demo/reconci…`；
- `claw4j_run.approval_request` 里状态 `pending`——命令还没执行，但**已经注定跑不通**。

`SandboxedExecBackend#displayDirectory()` 在容器模式下报的确实是 `/workspace`，所以审批摘要那一行
是对的；错的是**模型写的命令**，而它没有任何地方被告知"你在容器里，工作区是 /workspace"。

## OpenClaw 怎么处理的（2026-12-04 查 `gateway/sandboxing/workspace-access`）

| 它的事实 | 对我们的意义 |
| --- | --- |
| `workspaceAccess` 三档：`none`（默认，不暴露 agent 工作区）/ `ro`（只读挂到 **`/agent`**，并**禁用 `write`/`edit`/`apply_patch`**）/ `rw`（读写挂到 **`/workspace`**） | 它把"只读"做在**工具层**（禁掉写工具），不是只靠挂载参数。我们的库挂载只有读写，`ro` 那条只能是假的——这是真差距，不是措辞问题 |
| **文件工具以沙盒根为基准**（"the `read` tool is sandbox-rooted"） | 它解决路径问题的办法是**把路径语义统一到容器视角**，不是给命令串做替换，也不是只靠一句提示词 |
| 技能物化到固定路径：`/workspace/skills`、`/workspace/.openclaw/sandbox-skills/skills` | 模型看到的就是容器里点得到的路径 |
| 生成类工具在结果里回一个 `Sandbox file` 路径字段 | 工具结果主动告诉模型"东西在容器里的哪儿" |
| 文档**没有**明说 system prompt 里写不写容器路径 | 推断它的主路是"工具/结果都按沙盒根"，提示词顶多是补充 |

**所以我们的次序要改**：上一版说"倾向甲+乙"，查完发现 OpenClaw 把重心放在**乙**（工具输出用容器视角）。
甲（提示词一句）可以先进去验证，但只做甲会有个漏洞：模型从 `Read` 的结果里读到的仍是宿主路径，
下一句照样写 `cd /Users/...`。

## 三种做法（要人拍，不自己选）

| 做法 | 怎么做 | 代价 |
| --- | --- | --- |
| 甲：提示词里加一句 | 开了沙箱时，系统提示里写"命令在隔离容器里执行，工作区挂载在 `/workspace`，宿主路径不可用" | 一句话的成本；但它是"用提示词补能力"，与 AGENTS.md「不许用提示词绕过机制」那条要划清界：这里缺的是**事实披露**，不是让模型多做一步 |
| 乙：工具返回值带路径 | `Read`/`Glob` 这些工具在容器模式下把结果里的路径改写成 `/workspace/...` | 改的是工具输出，覆盖面最广；但改写路径容易把"真路径"弄丢，排错时对不上 |
| 丙：命令里的宿主前缀重写 | `SandboxedExecBackend` 把命令串里出现的宿主工作区前缀替换成 `/workspace` | 最"省事"，也最危险：字符串替换会把引号里的内容一起改，而且掩盖了"模型不懂环境"这件事 |

倾向甲 + 乙一起（披露事实 + 让读到的东西自洽），丙不做。**但这三条要人拍，票面不动手。**

## 乙 做不了那么轻（2026-12-04 查完工具归属）

上一版把乙写成「把 `Read`/`Glob` 结果里的路径改一下」。查了代码，**改不动**：

`Read` / `Grep` / `Glob` 不是我们的类，是 `org.springaicommunity.agent.tools` 里的
`FileSystemTools` / `GrepTool` / `GlobTool`，在 `AgentToolsAutoConfiguration` 里用
`workingDirectory(root)` + `allowedDirectory(root)` 装配（`root` 是宿主目录）。
要让它们吐容器路径，只有两种改法，两种都得人拍：

1. **在它们外面包一层改写结果**——正是用户 2026-12-04 明确否掉的「自己包装」；
2. **让它们以容器为根**——它们要的是一份能读的文件系统，而容器里的文件只能用 `docker exec` 摸到，
   等于重做一套容器后端文件工具。这是新的架构件，不是改写一行输出。

**根因是形态差异，不是漏了一处**：OpenClaw 把**整个 agent** 放进沙箱跑（它自己的文件工具就在
容器里），我们只把 `exec` 放进容器，文件工具仍在宿主。所以"对齐它的路径语义"必然要先把
"谁在容器里"这件事对齐，这不是一张票能塞下的。

**（2026-12-04 晚已裁决并落地，见上面「收口」；这一节留作当时的判断记录）** 当时的结论是：要么把文件工具搬进容器（大件），要么先接受
"文件工具看宿主、exec 看容器"这个混合形态、只在提示词与技能文案里把两个视角说清（小件，现在就能做）。

### 小件里能做的（不需要裁决、也不包装工具）

技能的 `SKILL.md` 本来就是给模型看的说明，**让它把容器里那条命令写全**，与 OpenClaw 把技能物化到
`/workspace/skills` 是同一个思路（技能自己知道自己在哪儿）：

```
python3 /workspace/skills/reconcile-triage/scripts/reconcile.py --file /workspace/demo/reconcile/refunds-2026-11.csv
```

单段命令，白名单放行就能直接跑，不用审批——这正是"模型调用沙箱里的脚本"要演的那一步。

## TDD 用例清单（乙 部分作废，等裁决后重写）

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 开了沙箱时提示里带容器路径 | `SandboxPromptSectionTest#onPutsContainerPathsIntoTheSystemPrompt` | 提示里没有 `/workspace` | ✅ |
| 没开沙箱时不带这句 | `SandboxPromptSectionTest#offGivesNothing` | 宿主模式也冒出容器路径 | ✅ |
| 工具返回的路径与容器一致 | 作废：工具不是我们的类，见上 | — | ❌ |


## 收口（2026-12-04 晚）：乙 不需要自研，库自带一个 Workspace

上一节判断"乙做不了那么轻"，是把 `Workspace` 当成接口占位了。查了 jar 里的实现，它已经是成品：

```
DockerCliExecBackend#workspace()
    root()    → 宿主上被挂载的那个目录（文件/搜索工具读它）
    display() → 把宿主路径改写成容器路径（给命令、技能基准目录、提示用）
```

库自己的注释就写着 `file/search tools operate host-side through the mount`——**它压根没打算把文件工具
搬进容器**，它靠 bind mount 让两边是同一份文件，再用一个对象说清"宿主哪个目录就是容器哪一处"。

所以落法是接线，不是新件：

| 改了什么 | 在哪 |
| --- | --- |
| `execContainer` 返回具体类型 `DockerCliExecBackend`（`ExecBackend` 接口上没有 `workspace()`） | `claw4j-core/.../exec/sandbox/SandboxBackends.java` |
| 容器后端单独成 bean，供别处取 `workspace()` | `ExecAutoConfiguration#sandboxExecBackend` |
| `agentWorkspace`：有容器后端就用它的 `workspace()`，没有就退回文件工具的边界目录 | `AgentToolsAutoConfiguration` |
| 三个工具改用库的 `builder().workspace(w)`（`FileSystemTools` 原先连工作目录都没给） | 同上 |
| 提示段跟着改：两边用同一条相对路径；`Glob` 的绝对路径把工作区前缀换成 `/workspace` | `SandboxPromptSection` |

启动日志可核：`文件工具的边界目录：<仓库根>，工作目录：<仓库根>/examples`——工作目录等于容器里
`/workspace` 的宿主对应，这是接线生效的标志。

复核：2026-12-04 `./scripts/verify.sh` 全绿（失败 0 / 错误 0 / 跳过 0）；
启动日志 `文件工具的边界目录：<仓库根>，工作目录：<仓库根>/examples`。
用例侧由 `SandboxPromptSectionTest` 四组断言钉住（含"不许出现 `examples/`、`/Users/`"），
`AgentToolsTest` / `ExecToolTest` 覆盖三个工具装配后上下文仍能起来。

**没有**自研 `Workspace`、没有包工具、没有改写命令里的路径。`display()` 暂时只用于"技能基准目录"
那条链路（本票范围外），提示段里那句换算是按 `CONTAINER_WORKDIR` 常量写的，不含任何部署目录。

## 不做

- 不重写命令串（丙）。
- 不在这一票里改"要不要给模型看宿主路径"的其它出口（技能文件里的写法、示例目录里的 README 路径）。
