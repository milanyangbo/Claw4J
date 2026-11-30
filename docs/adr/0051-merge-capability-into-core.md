# 0051 能力层并进 core：模块减一，边界从 POM 降到包

- Status: accepted
- Date: 2026-11-30
- 裁决：`claw4j-capability` 整个并入 `claw4j-core`，模块数 10 → 9；core 从「只依赖 slf4j 的契约层」
  变成「平台层」，允许依赖 Spring AI / MCP SDK / micrometer；原先由 POM enforcer 守的「零框架」
  降级为 ArchUnit 的**包级**约束，只对 `domain` / `channel` / `chunk` 三个包成立；包按功能重排，
  不再有 `capability` 这一层包装名。

## 背景

合并前是两个模块：`claw4j-core`（66 个类，只依赖 slf4j，pom 里一条 enforcer 规则禁止声明 Spring）
与 `claw4j-capability`（42 个类，依赖 `spring-ai-client-chat`、`spring-ai-starter-mcp-client`、
`spring-boot-starter`、`agent-utils`（含 docker-cli）、`spring-web`、micrometer）。

这条边界当初是为插件作者立的：接一条 Telegram 通道时只依赖 core，classpath 里不会出现飞书 SDK，
也不会出现 Spring（`CoreBoundariesTest` 的类注释原话）。ADR-0010 记着模块分层与依赖方向。

用户裁决合并，理由是模块数本身在付成本：9 个业务模块里 `capability` 只装「工具怎么声明、怎么执行」，
它和 core 之间没有任何可选性——`claw4j-agent` / `rag` / `app` / 两个 example 全都同时依赖两者，
没有一处部署只依赖其中一个。

## 裁决

1. **模块合并，不保留同名包。** `claw4j-capability` 的 42 个类进 core；包名去掉 `capability` 这一层，
   按功能落到下面这张表。`io.github.claw4j.capability` 从此不存在。
2. **零框架边界降级，不取消。** core 的 pom 不再有「禁 Spring」那条 enforcer（它现在必然会红）；
   `CoreBoundariesTest` 的三条包级规则原样保留并继续生效：
   - `domain..` 只依赖 JDK；
   - `channel..` 只依赖 JDK / slf4j / domain；
   - `chunk..` 只依赖 JDK。

   区别要说清：以前「有人在 core 的 pom 里加 Spring」会当场编译失败（validate 阶段），现在只有
   **那三个包里的 import** 会被拦下。这是这次合并真实的代价，不是等价替换。
3. **包按功能重排。** 判据是「读包名能知道它在回答什么问题」，并且与 core 已有的平铺风格一致
   （`persona` / `plugin` / `secret` / `chunk` 都是顶层，不套 `impl`）。

| 原包 | 新包 | 装什么 |
| --- | --- | --- |
| `capability.tool` | `tool` | 工具台账（`ToolCatalog`） |
| `capability.untrusted` | `tool.untrusted` | 工具返回值的结果包装（边界、净化、可疑度上报） |
| `capability.builtin.system` | `tool.builtin.system` | 系统状态工具与容器限制 |
| `capability.builtin.agenttools` | `tool.builtin.defaults` | 默认工具（文件、搜索、抓网页、计划）的装配与配置 |
| `capability.mcp`（`http` / `stdio`） | `mcp`（`http` / `stdio`） | MCP 客户端、端点、提供者——它是工具来源，但有自己的协议边界 |
| `capability.skill` | `skill` | 技能的加载与信任 |
| `capability.exec` | `exec` | 执行策略、审批接缝、命令回调 |
| `capability.sandbox` | `exec.sandbox` | 沙箱后端注册与配置（沙箱是执行的一种实现） |
| `capability.LaunchDirectoryEnvironmentPostProcessor` | `launch` | 启动目录属性（与业务能力无关，单独一层） |

`untrusted` 从顶层挪进 `tool` 是因为它与 `domain.untrusted` 同名不同义：那边是**数据**的形状
（`ExternalContent` / `PromptData`），这边是**工具返回值**的包装器，两个都叫 untrusted 会让人以为是一层。
`mcp` 与 `skill` 保持顶层而不是塞进 `tool`：它们是两种独立的扩展方式（协议客户端、提示词包），
不是工具的两种。

4. **测试文件数上限 20 → 30。** core 测试 14 个、capability 15 个，合并 29 个，超过
   `scripts/verify.sh` 的 `MAX_FILES`。抬上限而不是并文件：这些文件是按**功能**切的（一个文件就是
   一类工具或一条接缝的全部行为），硬并会撞 26 个 `@Test` 的另一条上限（`ChatPipelineTest` 与
   `ObservabilityTest` 已经顶在那里）。

## 后果与记账

- **插件作者的 classpath 变胖了**：只依赖 core 接一条通道，现在会带进 Spring AI、MCP SDK、
  docker-cli 与 micrometer。这是合并的直接代价，没有缓解办法——想两头都要，只能保留两个模块。
- `claw4j-core` 的 pom 描述与 `CoreBoundariesTest` 的类注释都要改：它们的原话是「这个模块只有 slf4j」。
- 5 个模块的 pom 去掉 `claw4j-capability` 依赖（core 传递带上）：`agent` / `rag` / `app` /
  `example-sales` / `example-mcp-server`。
- 文档里凡写「`claw4j-capability` 负责工具声明」的地方要改：README、CONTRIBUTING、
  `docs/design/capability-layers.md`、`extension-points.md`、`pitfalls.md`、`examples/README.md`。
  ADR 是历史记录，不改正文；ADR-0010 加一行「已被 0051 取代」。
- 合并之后 `claw4j-agent` 仍然是 core 之上的唯一编排层，依赖方向没变；变的是「core 里允许出现框架」。
