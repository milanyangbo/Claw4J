# ADR-0055：工具准入独立成模块 `claw4j-toolaccess`

**日期**：2026-12-01
**状态**：accepted

## 背景

`claw4j-agent` 现在 132 个类、23262 行，是唯一一个「什么都往里放」的编排层。里面
`io.github.claw4j.agent.toolaccess` 有 13 个类、2893 行，回答的问题与编排无关：

> **这一轮对话，模型能看见、能检索到哪些工具。**

它管三件事：披露循环（`DisclosureToolCallingAdvisor` / `ToolSearch`）、检索索引栈
（`HybridToolIndex` / `RuleToolIndex` / `NamespacedToolIndex` / `TranslatedVectorIndex` /
`ToolVectorStore` / `ToolDescriptionTranslator` / `DescriptiveToolSearchTool`）、画像与策略
（`ToolPolicyAssembler` / `ToolsProperties` / `ToolCategories`），外加一份检索配置
（`ToolSearchProperties`）。

这条边界值得单独成模块，有两条硬依据：

1. **它有自己的持久化 schema**：`claw4j_tool`（`V7__tool_index.sql` 的 schema、
   `V8__tool_description.sql` 的译文表），与 `claw4j_rag`、`claw4j_agent` 一行都不共享。
   `ToolVectorStore` 的类注释写的正是「工具向量一旦挤进知识库那张表，业务问答会冒出『Glob
   是文件匹配工具』」——这个隔离现在是靠代码里两处字符串碰巧不同维系的。
2. **它与 agent 其余部分是两个互不相干的变化原因，且都过千行**：toolaccess 2893 行
   （工具准入，是安全边界，改动来自「模型该看到什么」），observability 3479 行
   （观测，改动来自「要采什么指标」）。ADR-0010「什么时候该拆模块」的第三条判据原文就是
   「模块内出现两个以上互不相干的变化原因且都超过千行时拆」。

ADR-0010 的判据二与判据三，这次同时成立。

## 可选方案

| 方案 | 形态 | 代价 |
| --- | --- | --- |
| A. 独立模块（选中） | 13 个类 + `ToolCallBudget` 搬进 `claw4j-toolaccess`，模块 9 → 10 | 反向依赖要解 2 处；10 个测试文件改 import；`verify.sh` 的 `MODULES` 加一项 |
| B. 留在 agent，只加 ArchUnit 包级规则 | 零搬迁，照 ADR-0051 的方向把边界从 POM 降到包 | 守不住「独立 schema」这条：规则能禁 import，禁不了「谁拥有 `claw4j_tool`」；包级规则也不会让新来的读者知道这块是安全边界 |
| C. 独立模块，但不搬迁移 | 只搬 Java 包，`V7` / `V8` 留在 agent | 判据二就落空了——schema 的所有权写在代码里，迁移却跟着别的模块走，下一个人改维度必然只改一处 |

选 A。B 被否的理由是它守不住这次真正想守的东西：搬迁的目的不是「不许 agent 的别处 import
toolaccess」，而是「`claw4j_tool` 这一份 schema 与它的读写代码在同一个模块里」。

## 裁决

1. **新模块 `claw4j-toolaccess`**，包 `io.github.claw4j.toolaccess`（去掉 `agent` 这一层）。
   与 ADR-0051「合并时不留同名包装名」是同一条口径：包名不该出现上一级模块的名字。
2. **搬 15 个类**：13 个 + `agent.turn` 里的两个——`ToolCallBudget`（97 行，纯 Spring AI 工具类，
   只造 `ToolCallingManager`）与 `UndisclosedToolFallback`（68 行，模型点名了没披露的工具时
   回一条工具结果）。
3. **这两个必须跟着走，不能留**：`ToolSearch#toolLoop` 拿 `ToolCallBudget` 造
   `ToolCallingManager`，而 `ToolCallBudget` 又引用同包的 `UndisclosedToolFallback`
   （包级可见，只有它在用）。留在 agent 就是 `toolaccess → agent` 的环。它们是
   「一轮最多调多少次工具」「点名了看不见的工具怎么办」——本来就是工具准入的一部分，
   不是对话编排。
4. **反向依赖只解两处**：
   - `ToolPolicyAssembler` 引用 `ScheduleTools.CREATE/LIST/CANCEL` 三个**名字常量**。
     在 core 新建 `io.github.claw4j.tool.BuiltinToolNames`，放这四个名字（含已有的
     `TODO_TOOL_NAME`）；`ScheduleTools` 与 `AgentToolsAutoConfiguration` 的常量改成引用它，
     **字段名不变**，调用方零改动。
   - `ToolSearch` 引用 `ToolCallBudget` —— 随第 3 条一起搬进新模块，环自然消失。
5. **`V7__tool_index.sql` / `V8__tool_description.sql` 跟着搬**。两份迁移只建 `claw4j_tool`
   与译文表，与新模块一一对应。Flyway 的 `classpath:db/migration` 跨 jar 汇总这件事
   `claw4j-example-sales` 的 `V1` / `V2` 已经在证明；`claw4j-app` 不必改配置（它依赖 agent，
   agent 依赖新模块，传递带上）。迁移文件内容一个字不改，Flyway 的 checksum 因此不变，
   已部署的库不会报 validation 失败。
6. **审批不进来**。`agent.approval`（14 个类 2115 行）管的是「看见了，要不要执行」，与
   「能不能看见」是两段。它反向依赖 agent 的四个横切服务
   （`audit.ToolCallAudit`、`session.SessionKeys`、`observability.MeteredToolCallback`、
   `advisor.PiiRedactor`），搬出来要么成环、要么连锁搬 4 个类。现在不动，留给以后的 ADR。
7. **依赖方向**：`claw4j-core` → `claw4j-toolaccess` → `claw4j-agent`。新模块**不依赖**
   `claw4j-model`、`claw4j-rag`、`claw4j-channel`（实测 import 里一个都没有）。
   需要的只有 core、`spring-ai-client-chat`、`spring-ai-tool-search-advisor`、
   `spring-ai-pgvector-store`、lucene、`spring-boot-starter`、`spring-boot-starter-jdbc`、micrometer。

## 代价

- **模块数从 9 回到 10**，与 ADR-0051 的减模块方向相反。这条要说清：0051 减的是
  `capability`——它与 core 之间没有任何可选性，所有模块都同时依赖两者；而 toolaccess 与
  agent 之间是有内容的边界（独立 schema + 独立变化原因），不是「拆了只为好看」。
  代价是父 POM 的 `modules` 多一行、`verify.sh` 的 `MODULES` 多一项、反应堆慢一点点。
- **10 个测试文件要改 import**（5 处 main + 10 处 test，见票面清单），2 个测试文件跟着搬。
  这是纯机械改动，但会同时碰到 `claw4j-app` 与 `claw4j-eval` 的测试。
- **覆盖率闸按模块算**：新模块必须自带够用的测试。实测 toolaccess 当前可执行行 755、
  已覆盖 646，**85.6%**，远在 60% 红线之上——这一条不构成风险，但不是零成本：
  `InjectedToolsAndSearchTest`（302 行）与 `ToolPolicyAssemblerTest`（256 行）必须一起搬，
  留在 agent 会让两边都掉。
- **包名变了**：`io.github.claw4j.agent.toolaccess.*` 消失。这是源码级破坏性改动，
  对仓库外没有任何影响（这些类不是插件契约的一部分），但文档里凡写全限定名的地方要跟着改。

## 退场条件

出现下面任一条，把模块并回 agent：

- toolaccess 与 agent 之间出现第三个反向依赖，每次改动都要两边一起改；
- 前端部署开始只依赖 agent 而单独引入 toolaccess 的场景始终没有出现，
  且模块数再次成为讨论焦点（那时照 ADR-0051 的方式并回，边界降级成包级 ArchUnit 规则）。

## 修订（2026-12-05）：迁移不再按模块分家，判据二撤销

本 ADR 的判据二（「新模块自己带 DDL，迁移在本模块的 jar 里」）在 2026-12-05 撤销：
十二份迁移合并成全库一份基线 `claw4j-agent/src/main/resources/db/migration/V1__schema.sql`
（原因见 ADR-0001 的同日修订）。于是 `claw4j-toolaccess` 不再有 `db/migration`，
`ToolIndexSchemaTest#theToolSchemaMigrationsShipWithThisModule` 一并删除。

**没有替代性损失**：「schema 真的建出来了」改由 `BuildContractTest` 在真库上断——它本来
就断言六个 schema 的集合与 `claw4j_tool.tool_description` 的存在。留下的是同一条用例里的
另一半：`ToolVectorStore.SCHEMA` 只准有一处定义（名字仍是本模块的东西）。

**代价要说清**：这条判据原本挡的是「谁改了向量维度只改一处」——DDL 与常量分居两个模块时，
搬没搬过来编译不会告诉你。现在 DDL 只有一份，那个形态的漂移不再可能；换来的是
「哪张表属于哪个模块」只能从 schema 名与代码读，不再由文件位置表达。
