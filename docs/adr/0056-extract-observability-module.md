# ADR-0056：观测独立成模块 `claw4j-observability`

**日期**：2026-12-01
**状态**：accepted

## 背景

`claw4j-agent` 现在 132 个类、23262 行，其中的 `io.github.claw4j.agent.observability`（18 个文件、
3479 行）是最大的一块——比刚从它里面切走的 toolaccess（2893 行）还大。它回答的问题与编排无关：

> 这一轮跑下来的东西，以什么形状被记录下来：span、指标、日志、评分的落点。

它管四件事：OTel provider 与出口（`ObservabilityAutoConfiguration` 519 行、
`ObservabilityProperties` 484 行、`SinkConfiguredCondition`、`ExportHealth*`）、
LLM 内容的 span 属性（`LlmContentObservationHandler` 928 行）、
工具与索引的计量包装（`MeteredToolCallback`、`MeteredToolIndex`）、
以及质量评分的落点（`quality` 子包，416 行）。

判据只有一条，但成立得比 toolaccess 那次更直接：

- **ADR-0010 判据三**：模块内出现两个以上互不相干的变化原因且都超过千行。observability 3479 行
  （改动来自「采什么、往哪导」），audit 2129 行（「记什么事实」），approval 2115 行
  （「谁批的」）——三个变化原因，三种人关注。

**判据二这次不成立**，要说清：toolaccess 有 `claw4j_tool` 这份自己的 schema，observability
**一个表都没有**（实测 `grep JdbcTemplate|DataSource` 在整包里零命中）。它靠的是判据三这一条，
不像上次那样两条同时成立。

## 可选方案

| 方案 | 形态 | 代价 |
| --- | --- | --- |
| A. 独立模块，`MeteredToolCallback` 留在 agent（选中） | 17 个类搬走，一个跨界的类留在它跨的地方 | 工具的计量包装分成两处：`MeteredToolIndex` 在新模块、`MeteredToolCallback` 在 agent |
| B. 全搬，把 `MeteredToolCallback` 的审计那半拆出来 | 18 个类都进去 | 要把「写审计事件」与「记指标」拆成两层委托，审计事件的时序（`awaitingApproval` → `toolStarted` → `toolFinished`）要整条重新验一遍——那是另一件事 |
| C. 不拆，留在 agent 里只加 ArchUnit 包级规则 | 零搬迁 | 守不住这次要守的东西：observability 的 3479 行仍与编排共用同一个 jar，换一个后端（比如自建 collector）要动整个 agent 的发布 |

## 裁决

1. **新模块 `claw4j-observability`**，包 `io.github.claw4j.observability`，`quality` 子包保留
   （`QualityEvaluation` / `QualityScoreSink` / `OtelEventSink` / `LangfuseScoreSink` 是一件事的
   四个落点，不拆）。
2. **搬 17 个类**：`ObservabilityAutoConfiguration`、`ObservabilityProperties`、
   `LlmContentObservationHandler`、`MeteredToolIndex`、`SessionBaggageSpanProcessor`、
   `TraceIdMdcHandler`、`FirstChunkTimes`、`GenerationRefs`、`ExportHealth`、
   `ExportHealthSpanExporter`、`ExportHealthLogRecordExporter`、`SinkConfiguredCondition`、
   `LogsConfiguredCondition`，加 `quality` 的四个。
3. **`MeteredToolCallback` 留在 agent。** 它同时写审计（`ToolCallAudit` / `AuditEvent`，都在
   `agent.audit`）与指标。搬它 = `observability → agent` 的环；拆它 = 方案 B。
   留在 agent 是「不属于任何一边的那一个类，放在它跨的那个地方」。
4. **依赖方向**：`core` → `model` → `observability` → `agent`。新模块**要依赖 `claw4j-model`**
   （`CacheUsage`、`ModelRoles`、`ModelRole`、`ModelReasoning`——缓存命中、模型角色、推理档位这几项
   是 span 属性的一部分）。这是它比 toolaccess 多出来的一条边：toolaccess 不认识 model，
   observability 必须认识，因为「这一轮用了哪个模型、省了多少缓存」正是它要记的东西。
   不依赖 `toolaccess` / `rag` / `channel`。
5. **4 个测试文件跟着搬**：`observability/GenAiMetricsTest`（675 行）、
   `quality/QualityEvaluationTest`（256）、`ReactorPropagationTest`（135）、
   `ConsoleSpanExportTest`（123）。
   `ObservabilityTest`（1006 行）**留下**：它测的是整机装配（audit、approval、schedule、turn
   全在里面），搬不动，见票面缺口。
6. **自动配置的注册文件跟着拆**：`ObservabilityAutoConfiguration` 原来列在
   `claw4j-agent/src/main/resources/META-INF/spring/…AutoConfiguration.imports` 里。
   只搬类不改这个文件，整机启动会直接崩，而报错信息被 Spring 的 context 缓存错误盖住，
   看不出「类找不到」。新模块自带一份 imports，agent 那行删掉。
7. **`LlmContentObservationHandler.CONTEXT_TOOL_FAILURE` 从包级可见改为 `public`**：写这一笔的
   `MeteredToolCallback` 留在 agent，读它的 handler 搬走了，两边不再同一个包。
   它因此是一条**跨模块契约**——改这个键名必须两个模块一起改，否则工具失败会静默显示成 OK。

## 代价

- **模块数 10 → 11**，而且这是同一天第二次加模块。ADR-0051 的方向被连续拉反两次，
  要说清区别：0051 减的是 `capability`——它与 core 之间没有任何可选性，所有模块都同时依赖两者；
  而 observability 与 agent 之间是有内容的边界（3479 行的观测实现，与「对话怎么走」无关）。
- **`MeteredToolCallback` 留在原地是真实的认知成本**：工具的观测包装从此分在两处，
  `MeteredToolIndex` 在新模块、`MeteredToolCallback` 在 agent。新人问「工具的指标在哪加」
  会拿到两个答案。记进票面缺口，不假装它不存在。
- **覆盖率闸要重算**：observability 现在 80.5%（769 可执行行、已覆盖 619），但撑起这 619 行的
  有一部分来自 **留下的** `ObservabilityTest`。搬到新模块的 4 个文件够不够 60%，要跑完才知道
  （toolaccess 那次就是 46.3% → 补测试 → 70.2%）。不够就补，不许改闸。
- **pom 明显变胖**：一整套 OpenTelemetry（api / sdk / exporter-otlp / exporter-logging）加
  micrometer-tracing、jul-to-slf4j、reactor-3.1 instrumentation。这些原先在 agent 的 pom 里，
  搬过去之后 agent 要靠传递依赖拿——**agent 的 pom 里那几条要删掉**，否则同一个坐标两处声明。
- **okio 的版本从"碰巧对"变成"必须钉"**：classpath 上一直有两个 okhttp——`spring-ai-openai` 的
  4.12.0（带 okio 3.6.0）与 OTLP sender 的 `okhttp-jvm` 5.5.1（要 okio 3.18.1）。
  谁赢取决于**深度**；观测搬进独立模块后 exporter 层级深了一格，3.6.0 压过 3.18.1，
  症状是 `NoSuchMethodError: okio.Okio.socket(java.net.Socket)`——一段 span 都发不出去，
  而堆栈里只看得见 okhttp。根 pom 的 `dependencyManagement` 因此钉死 `okio` / `okio-jvm` 3.18.1。
  这是搬家暴露的既有隐患，不是搬家引入的。

## 退场条件

出现下面任一条，并回 agent：

- 观测开始需要读 agent 的内部状态（会话、run、审批）才能真正记录，第三条边界被反复突破；
- JaCoCo 的分模块闸要求把 agent 的集成测试拆碎才能满足，说明这条边界把测试结构带坏了。
