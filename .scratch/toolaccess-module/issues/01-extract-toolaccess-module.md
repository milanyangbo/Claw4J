# 票 01：抽出 `claw4j-toolaccess`，解两处反向依赖，迁移跟着走

**Status:** resolved

**裁决来源：** ADR-0055（本票一并新增）。模块边界与依赖方向的变化，属架构决定。

## 一句话

把 `io.github.claw4j.agent.toolaccess`（13 个类）与 `agent.turn` 里的 `ToolCallBudget`、
`UndisclosedToolFallback`（合计 15 个类）搬成新模块 `claw4j-toolaccess`，包名
`io.github.claw4j.toolaccess`；`claw4j_tool` 的两份迁移跟着走；**一行业务逻辑都没改**。

## 事实（搬迁前核实，不是印象）

- **它已经存在**：`claw4j-agent` 里的 `agent.toolaccess` 有 13 个类、2893 行。
  这一票是搬家，不是新写。
- **对外只有 2 处反向引用**：`ToolPolicyAssembler` 要 `ScheduleTools` 的三个名字常量；
  `ToolSearch` 要 `ToolCallBudget`。其余全是 core。
- **它有自己的 schema**：`ToolVectorStore.SCHEMA = "claw4j_tool"`，
  迁移是 `V7__tool_index.sql`（只建 schema，表由 `PgVectorStore` 建）与
  `V8__tool_description.sql`（译文表）。
- **外部依赖干净**：只要 core + Spring AI（tool / chat / vectorstore / embedding）+ lucene
  + `spring-boot-starter(-jdbc)` + micrometer。**不碰 `claw4j-model`、`claw4j-rag`、
  `claw4j-channel`**，import 里一个都没有。
- **全仓规则自动覆盖新模块**：`BuildContractTest` 扫的是所有 `claw4j-*` 目录，不读硬编码清单。
- **没有 configuration-processor**：四个模块的 pom 里都没有，搬 `@ConfigurationProperties`
  不涉及元数据生成。

## 方案（按实际落地的顺序）

1. 父 POM 的 `modules` 里，`claw4j-toolaccess` 插在 `claw4j-core` 之后。
2. 搬 15 个类：13 个 toolaccess 的 + `ToolCallBudget` + `UndisclosedToolFallback`。
3. core 新建 `io.github.claw4j.tool.BuiltinToolNames`（四个名字）；
   `ScheduleTools.CREATE|LIST|CANCEL`、`AgentToolsAutoConfiguration.TODO_TOOL_NAME`、
   `ToolPolicyAssembler` 的禁项清单都改成引用它，**字段名与取值不变**。
4. `V7` / `V8` 移到 `claw4j-toolaccess/src/main/resources/db/migration/`，内容一个字没改。
5. 改 import：`agent` 5 处 main、10 处 test；`claw4j-app` 与 `claw4j-eval` 各若干。
   `claw4j-agent/pom.xml` 去掉两条 lucene（本模块已经一个 `org.apache.lucene` 的 import 都没有）。
6. `scripts/verify.sh` 的 `MODULES` 加 `claw4j-toolaccess`，`MAX_FILES` / `MAX_METHODS` 不动。

## TDD 用例清单

| 判什么行为 | 用例名 | 结果 |
| --- | --- | --- |
| 新模块只认 core，不认 agent / model / rag / channel | `ToolAccessBoundariesTest`（`@ArchTest` 是字段不是方法，这里只点类名） | ✅ |
| ~~`claw4j_tool` 的两份迁移在新模块的 classpath 上~~ | ~~`ToolIndexSchemaTest#theToolSchemaMigrationsShipWithThisModule`~~ | 撤销（2026-12-05 迁移合并成一份全库基线，用例随之删除；「schema 真的建出来了」由 `BuildContractTest` 在真库上断） |
| schema 名只有一个定义，取值 `claw4j_tool` | `ToolIndexSchemaTest#theSchemaNameIsDefinedOnce` | ✅ |
| 四个内建工具名的取值不变 | `BuiltinToolNamesTest#theFourNamesKeepTheirValues` | ✅ |
| 三个定时任务名字面量在 main 源码里只有一处 | `BuiltinToolNamesTest#theLiteralsLiveInOnePlace` | ✅ |
| 分组：配置优先，否则取名字前缀 | `ToolIndexStackTest#categoriesComeFromConfigThenNamePrefix` | ✅ |
| 分组收窄真的发生，且收窄后一页仍然满 | `ToolIndexStackTest#categoryFilterNarrowsWithoutShrinkingThePage` | ✅ |
| 规则命中把点名的工具提到最前 | `ToolIndexStackTest#rulePutsItsToolFirst` | ✅ |
| 规则不命中透传、点名不存在的跳过、正则错在构造时炸 | `ToolIndexStackTest#rulesStayOutOfTheWay` | ✅ |
| keyword-weight 两端各归一端 | `ToolIndexStackTest#keywordWeightDecidesWhoWins` | ✅ |
| 融合按名次不按原始分 | `ToolIndexStackTest#fusionUsesRanksNotRawScores` | ✅ |
| 译文关着时入库与检索都走原文 | `ToolIndexStackTest#translatedIndexPassesThroughWhenOff` | ✅ |
| 子代理仍然看不见定时任务（搬迁后行为没变） | `ToolPolicyAssemblerTest#everySubagentDeniesScheduledTasks` | ✅ |
| 披露循环仍然认得出工具（搬迁后行为没变） | `InjectedToolsAndSearchTest#injectedToolsSurviveTheRebuild` | ✅ |

复核：2026-12-01 `./scripts/verify.sh` —— 构建与测试全绿，**1116 用例**（原 1104 + 本票新增 12），
失败 0 / 错误 0 / 跳过 0。`claw4j-toolaccess` 4 个测试文件、单文件最多 15 个方法、
行覆盖率 **70.2%**；`claw4j-agent` 从 23 个测试文件（搬出 2、新增 2 后仍 23）、覆盖 64.6%。
门禁脚本最后一行仍报红，红的是 `claw4j-core` 的 `ExecToolTest` 有 27 个方法（超 26）——
该文件本票未触碰，属既有问题，见「缺口」。

## 实现时发现的三处，票面已按实际改

1. **是 15 个类，不是 14 个。** `ToolCallBudget` 还引用同包的
   `UndisclosedToolFallback`（68 行，包级可见，只有它在用）。那不是 import 而是同包引用，
   所以「两处反向依赖」的清单里没显出来——编译时才炸。它做的是「模型点名了一个没披露的工具
   时回一条工具结果」，本来就是披露这一半的事，跟着搬是对的。
2. **`ToolPolicyAssemblerTest` 不能原样搬。** 它断言的是 `ScheduleTools.CREATE/LIST/CANCEL`，
   而 toolaccess 不认识 agent。改成断言 `BuiltinToolNames.*` 之后才搬得动——
   这反过来说明第 3 条那个 core 常量是必须的，不是顺手加的。
3. **`"TodoWrite"` 的扫描范围收窄了。** `BuiltinToolNamesTest` 原本想连 `TodoWrite` 一起扫，
   实测发现 `claw4j-core` 的 `ToolGroups` 里也有一处，而那里有明确裁决：清单里的名字就用
   字面量，不绑到 `@Tool(name = …)`，漂移由 `ToolProfile#select` 兜。所以只扫三个定时任务名，
   `TodoWrite` 那一处不动。

## 缺口

- **新模块的边界规则只保护到 model 这一层。** `ToolAccessBoundariesTest` 写在 `claw4j-agent`
  里（两边的类都得在 classpath 上才可能红）。`agent..` 那一条其实主要由 Maven 反应堆挡
  （成环编译不过），规则是给读代码的人一个落点；`rag..` / `channel..` 现在不在本模块
  classpath 上，规则里的那两项是声明而非有效检查。真正的保证是「pom 里没有那条依赖」。
- **`claw4j_tool` 的 schema 归属只在编译期成立，不在运行期。** 新模块可以加一条
  `@Component` 去写 `claw4j_rag`，ArchUnit 拦不住 SQL 字符串。这一条要靠
  `BuildContractTest#sessionSchemaLiteralLivesInOnePlace` 那类「字面量只许一处」的扫描，
  但它现在只覆盖 session schema。留作后续票。
- **`agent.approval` 与 toolaccess 的边界仍靠注释维系**：两者没有代码级依赖，
  也没有规则说清谁能读谁。等审批搬模块那次一起定。
- **`claw4j-core` 的 `ExecToolTest` 有 27 个 `@Test`，`verify.sh` 因此红。** 本票之前就是红的
  （该文件未改动），不属本票范围；修法是把两条同形状的断言并成一条，或按功能拆文件。
- **`claw4j-agent/pom.xml` 里还留着 `spring-ai-pgvector-store`**，而 agent 已经没有任何一处
  引用 `PgVectorStore`。它不是这次搬走的，不动它以免混入无关改动。

## 验收

- 上表 14 条全绿，逐条实测。✅
- `./scripts/verify.sh`：构建与测试全绿，失败 0 / 错误 0 / 跳过 0，1116 用例。✅
- 模块表里出现 `claw4j-toolaccess` 一行：4 个测试文件、最大方法数 15、行覆盖率 70.2%。✅
