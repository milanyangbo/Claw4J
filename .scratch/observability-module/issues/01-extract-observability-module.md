# 票 01：抽出 `claw4j-observability`，`MeteredToolCallback` 留在 agent

**Status:** resolved

**裁决来源：** ADR-0056（本票一并新增）。模块边界与依赖方向的变化，属架构决定。

## 一句话

把 `io.github.claw4j.agent.observability` 的 17 个类（含 `quality` 四个）搬成新模块
`claw4j-observability`，包名 `io.github.claw4j.observability`；`MeteredToolCallback` 留下；
**一行业务逻辑都没改**。

## 事实（搬迁前核实，已按实际修正）

- **规模**：18 个文件、3479 行。最大三个：`LlmContentObservationHandler` 928、
  `ObservabilityAutoConfiguration` 519、`ObservabilityProperties` 484。
- **它一个表都没有**：整包 `grep JdbcTemplate|DataSource` 零命中。ADR-0010 判据二（独立 schema）
  这次**不成立**，只有判据三成立——与 toolaccess 不同。
- **外部只有 10 处引用**：main 3 个、test 7 个。
- **对 agent 的代码级依赖只有 `MeteredToolCallback`**（它写 `AuditEvent`）。
- **对 model 的依赖是真的**：`CacheUsage` / `ModelRoles` / `ModelRole` / `ModelReasoning`。
- **搬迁前覆盖率 80.5%**（27 个类、769 可执行行、已覆盖 619）。

## 方案（按实际落地的顺序）

1. 父 POM 的 `modules` 里插在 `claw4j-model` 之后、`claw4j-agent` 之前。
2. 新模块 pom：`claw4j-core`、`claw4j-model`、`spring-ai-{client-chat,tool-search-advisor,rag}`、
   `opentelemetry-{sdk,exporter-otlp,exporter-logging}`、`opentelemetry-reactor-3.1`、
   `micrometer-{core,tracing}`、`micrometer-tracing-bridge-otel`、`jul-to-slf4j`、
   `spring-boot-starter(-autoconfigure)`。版本走根 pom 的 BOM。
3. 搬 17 个类 + 4 个测试文件；`ObservabilityTest` 留下。
4. 改 import：main 3 处、test 7 处。
5. `claw4j-agent/pom.xml` 删掉搬走的七个坐标（OTel 四件、micrometer-tracing 两件、jul 桥）。
6. `scripts/verify.sh` 的 `MODULES` 加 `claw4j-observability`。

## TDD 用例清单

| 判什么行为 | 用例名 | 结果 |
| --- | --- | --- |
| 新模块不认 agent / toolaccess / rag / channel | `ObservabilityBoundariesTest`（`@ArchTest` 是字段不是方法，只点类名） | ✅ |
| 反过来：它必须看得见 model（span 属性来自 model 层） | `ObservabilityBoundariesTest` | ✅ |
| 只开控制台也能建出 provider | `ConsoleSpanExportTest#consoleOnlyDeploymentStillBuildsAProvider` | ✅ |
| 每条 span 都进控制台出口 | `ConsoleSpanExportTest#everySpanEndsUpInTheConsoleExporter` | ✅ |
| 关掉开关就一条都不送 | `ConsoleSpanExportTest#consoleSpansCanBeTurnedOff` | ✅ |
| 默认是开 | `ObservabilityConfigBindingTest#consoleSpansAreOnByDefault` | ✅ |
| GenAI 指标名与口径不变（20 条） | `GenAiMetricsTest` | ✅ |
| 质量评分两条落点各自工作（8 条） | `QualityEvaluationTest` | ✅ |
| 跨线程 span 上下文接得上（2 条） | `ReactorPropagationTest` | ✅ |
| 整机装配与 trace 导出 | `ApplicationAssemblyTest`、`TraceExportTest` | ✅ |

复核：2026-12-01 `./scripts/verify.sh` —— 构建与测试全绿，**1118 用例**（原 1116 + 本票新增 2），
失败 0 / 错误 0 / 跳过 0。`claw4j-observability` 5 个测试文件、单文件最多 20 个方法、
行覆盖率 **69.4%**（不需要补测试）；`claw4j-agent` 从 23 个测试文件降到 20、覆盖 61.5%。
门禁最后一行仍红在 `claw4j-core` 的 `ExecToolTest` 27 个方法上，与上一票相同，未触碰。

## 实现时发现的四处，票面已按实际改

1. **自动配置的注册文件要拆。** `ObservabilityAutoConfiguration` 原来列在
   `claw4j-agent/src/main/resources/META-INF/spring/…AutoConfiguration.imports` 里。只搬类不改这个
   文件，整机启动直接崩：`ApplicationAssemblyTest` 26 条全 error（上下文加载失败），
   而报错信息里看不到"类找不到"这一层——它被 Spring 的 context 缓存错误盖住了。
   改成两边各一份 imports。
2. **`CONTEXT_TOOL_FAILURE` 得从包级可见改成 public。** 写这一笔的 `MeteredToolCallback` 留在
   agent，读它的 handler 搬走了，两边不再同一个包。它因此成了一条跨模块契约，
   注释里写清了"改这个键名要两个模块一起改，否则工具失败会静默显示成 OK"。
3. **`QualityEvaluationTest` 用了 agent 的 `FixedChatModel`。** 模块之间的测试 classpath 不共享，
   所以新模块自己留了一份（90 行），注释写明是模块边界逼的两份、没做成 test-jar 的理由。
4. **okio 版本打架，搬家把它暴露了。** `NoSuchMethodError: okio.Okio.socket(java.net.Socket)`，
   一段 span 都发不出去，堆栈里只看得见 okhttp。原因是 classpath 上两个 okhttp：
   `spring-ai-openai` 的 4.12.0（带 okio 3.6.0）与 OTLP sender 的 `okhttp-jvm` 5.5.1
   （要 okio 3.18.1）。**谁赢取决于深度**——观测搬进独立模块后 exporter 的层级深了一格，
   3.6.0 于是压过 3.18.1。在根 pom 的 `dependencyManagement` 里钉死 `okio` / `okio-jvm` 3.18.1
   （显式条目压过任何 import），两个 okhttp 都用它。

## 缺口

- **工具计量仍然分在两处**：`MeteredToolIndex` 在新模块、`MeteredToolCallback` 在 agent。
  问「工具的指标在哪加」会拿到两个答案。这是 ADR-0056 方案 A 的既定代价。
- **两份 `FixedChatModel`**：agent 一份、observability 一份，逻辑相同。改一边记得看另一边。
  做 test-jar 发布能消掉，但为 90 行替身配一条构建边不划算。
- **`claw4j-core` 的 `ExecToolTest` 有 27 个 `@Test`**（上限 26），`verify.sh` 因此一直红着。
  两票都没动它。

## 验收

- 上表 10 条全绿，逐条实测。✅
- `./scripts/verify.sh`：构建与测试全绿，失败 0 / 错误 0 / 跳过 0，1118 用例。✅
- 模块表里出现 `claw4j-observability`：5 个测试文件、最大方法数 20、行覆盖率 69.4%。✅
