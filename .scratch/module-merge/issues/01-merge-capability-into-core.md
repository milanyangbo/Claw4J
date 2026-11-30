# 票 01：把 claw4j-capability 并进 claw4j-core，包按功能重排

**Status:** resolved

**裁决来源：** ADR-0051（能力层并进 core：模块减一，边界从 POM 降到包）。

## 事实

| 项 | 数 | 出处 |
| --- | --- | --- |
| capability 源文件 | 42 | `find claw4j-capability/src/main -name "*.java"` |
| capability 测试文件 | 15 | 同上一层的 `src/test` |
| core 源 / 测试 | 66 / 14 | `find claw4j-core/src` |
| 外部引用 capability 包的文件 | 25 | 含 agent(10 主 + 5 测)、app(5 测)、channel(1 测)、eval(2 测)、example-mcp-server(1 测) |
| 依赖 capability 的模块 | 5 | agent / rag / app / example-sales / example-mcp-server |
| capability 的自动配置清单 | 7 行 | `META-INF/spring/...AutoConfiguration.imports` |
| capability 的 spring.factories | 1 行 | `LaunchDirectoryEnvironmentPostProcessor` |

三条会挡路的约束，逐条对过：

1. `claw4j-core/pom.xml` 的 enforcer 规则禁止声明 Spring / IM SDK → **必须删**，否则加依赖当场红。
2. `scripts/verify.sh:43` `MAX_FILES=20`，合并后 core 有 29 个测试文件 → 抬到 30（ADR-0051 裁决四）。
3. `CoreBoundariesTest` 里 kernel 那条规则禁依赖 `io.github.claw4j.capability..` → 这个包不存在了，
   规则要换成新包名（`tool` / `exec` / `mcp` / `skill`），否则规则匹配零个类，ArchUnit 对空集判失败。

## 步骤

1. `git mv` 42 + 15 个文件到 core 的新包路径（映射见 ADR-0051 的表）。
2. 全仓替换 `io.github.claw4j.capability.<子包>` → 新前缀；长前缀先替，最后才是根包下的
   `LaunchDirectoryEnvironmentPostProcessor`。每步断言替换次数，不靠 `sed` 静默成功。
3. core 的 pom 接收 capability 的 6 条依赖；删 capability 模块与它在 root pom 的 `<module>`；
   5 个模块删依赖。
4. 合并 `AutoConfiguration.imports`（7 个全限定名）与 `spring.factories` 到 core 的 resources。
5. 改 `CoreBoundariesTest` 的包白名单、`verify.sh` 的 `MODULES` 与 `MAX_FILES`。
6. 同步文档（README / CONTRIBUTING / design 三份 / examples），ADR-0010 加 superseded。

## TDD 用例清单

本票是搬移与包重排，**不新增行为**，所以没有新用例——判据是既有用例全绿，特别是这几条
（它们各自钉着一条会被搬移弄坏的接缝）：

| 判什么 | 用例 | 先红的样子 |
| --- | --- | --- |
| 工具清单与档位装配仍然成立 | `claw4j-app` `ToolProfileMatrixTest` / `ToolFilterBindingTest` | 包名改了但自动配置清单没改 → 工具一个都不在 |
| exec 审批链没断 | `claw4j-app` `ExecApprovalTest` | `ExecApprovalPort` 的注入点找不到实现 |
| 通道不许反向依赖 | `claw4j-channel` `ChannelBoundaryTest` | 白名单里还写着 `capability..`，规则匹配零个类 |
| core 的三条包级边界仍生效 | `claw4j-core` `CoreBoundariesTest` | 包名改了但 `@AnalyzeClasses` 没跟着改 |
| 工具检索在真目录上还能翻到 | `claw4j-eval` `ToolRetrievalSnapshotTest`（`-Peval`，手动） | `ToolIndex` 的包变了但导出脚本还指着旧名 |

**复核：2026-11-30 `./scripts/verify.sh`**（9 个模块全绿，失败 0 / 错误 0 / 跳过 0）。

## 验收

- `./scripts/verify.sh` 全绿（失败 0 / 错误 0 / 跳过 0），9 个模块，core 29 个测试文件不超新上限。
- `grep -r "io.github.claw4j.capability"` 在整个仓库（除 `.scratch/`、`.workbuddy/`、ADR 正文）零命中。
- 根 pom 的 `<modules>` 里没有 `claw4j-capability`；`mvn -o dependency:tree` 里 core 带着
  `spring-ai-client-chat` 与 `spring-ai-starter-mcp-client`。
- 起 `local` 实例问一句会调工具的话，`claw4j.tool.calls` 涨 1——证明自动配置在合并后仍然被装进容器。

## 结果（2026-11-30 23:32）

- `./scripts/verify.sh` 全绿：9 个模块，失败 0 / 错误 0 / 跳过 0；`claw4j-core` 108 个源文件、
  29 个测试文件（上限 30）、单文件最多 26 条、行覆盖率 84.5%（合并前 core 82.7%、capability 86.3%）。
- 包重排按 ADR-0051 的表落地：`tool` / `tool.builtin.{system,defaults}` / `tool.untrusted` /
  `exec` / `exec.sandbox` / `mcp` / `skill` / `launch`。`io.github.claw4j.capability` 只剩历史
  ADR 正文里的引用。
- 两处计划外的修正：
  1. **`spring-ai-agent-utils` 的 flexmark 排除必须去掉。** 合并前两份声明在不同模块里，
     能力层排除、agent 侧不排除，各取所需；合并后两条声明挂在同一个 artifact 上，Maven 按
     "先声明的那条"定传递依赖，core 这条带着排除成了净结果 →
     `NoClassDefFoundError: FlexmarkHtmlConverter`，起 `ToolProfileMatrixTest` 时红。
  2. **`claw4j-example-mcp-server` 的 test 依赖从 capability 换成 core。** 它的
     `ToolFilterIntegrationTest` 要 `McpToolProvider` / `McpConnection` / `McpServerEndpoint`
     与 `ToolFilter`，前三个在 core 的 `mcp`，最后一个在 `domain.principal`。
- `ToolsBoundaryTest` 从能力模块的根包挪到 `io.github.claw4j`（与 `CoreBoundariesTest` 并列），
  两条规则从"扫一个模块"改成"扫四个包"——合并后按包列，漏一个就是给那个包开口子。
