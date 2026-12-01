# 票 01：控制台打 span 行（官方 LoggingSpanExporter）+ 补两处埋点

**Status:** resolved

**裁决来源：** ADR-0054（本票一并新增）。三件事都是行为变化，其中「默认开」影响每个开了观测的部署。

## 一句话

要的是「一轮请求下来，控制台能看到 chat-client 多久、哪次工具调用、向量检索命中几分」。
logback 拿不到这些——它只有 MDC 里的 traceId/spanId，**span 名、耗时、属性都在 OTel SDK 里**。
所以出口挂在 `SdkTracerProvider` 上（官方 `LoggingSpanExporter`），logback 只负责前缀与 JUL 桥接。

## 事实（逐条核过，不是印象）

- `claw4j-app` **没有 `logback-spring.xml`**；日志只有 `application.yml:749` 的
  `logging.pattern.level: "%5p [%X{traceId:-},%X{spanId:-}]"`，traceId 由 `TraceIdMdcHandler` 塞进 MDC。
- `io.opentelemetry:opentelemetry-exporter-logging` 在中央仓库 **有 1.68.0**（与本仓钉的 OTel 同版本），
  内含 `LoggingSpanExporter`。但**本地 m2 只有 1.35.0** —— 现有构建常年走 `-o`，这一条要联网 resolve 一次。
- 它走 `java.util.logging`（1.35.0 的字节码里是 `java/util/logging/Logger`），**不是 SLF4J**；
  Boot 4.2.0-RC2 的 `LogbackLoggingSystem` 里搜不到 `SLF4JBridge` —— **不自动桥接**。
  `jul-to-slf4j` 已在 classpath。不装桥的后果是每条 span 打两行 JUL 中文格式、绕开 logback 前缀。
- 输出体是 OTLP 调试图：`'execute_tool query-sales' : <traceId> <spanId> [tracer: io.github.claw4j] AttributesMap{…}`，
  与需求里的 `span: tool query_order [210ms] status=OK` **不是同一形状**（用户已知并接受）。
- 真实 span 名（从本机 Jaeger 的 operations 接口取的，不是猜的）：
  `spring_ai chat_client`、`chat <模型名>`、`execute_tool <工具名>`、`claw4j.rag.retrieve`、
  `spring.ai.advisor`、`gen_ai.client.operation`、`execute_tool -ask-user-question-tool` 等。
  **列表里没有 embedding 相关的 span** —— 一个都没有。
- 原因在装配：`EmbeddingAutoConfiguration:88` 是自己 `new` 的
  `new BatchingEmbeddingModel(OpenAiEmbeddingModel.builder()…build())`，**没传 `observationRegistry`**。
  而 builder 上这个方法存在（`javap` 查过：`observationRegistry(io.micrometer.observation.ObservationRegistry)`）。
  也就是说这是**现成的没接**，不是要自研。
- `claw4j.rag.retrieve` 已经有 `claw4j.rag.top_k` / `candidates` / `injected` / `top_score` / `rerank` /
  `injected_chars`（`KnowledgeRetrievalPipeline:157`），**缺的是 scores 列表与 collection 名**。

## 方案

三块，各一小步：

**① `claw4j-app/src/main/resources/logback-spring.xml`**

控制台 appender + 与现在等价的 pattern（`%5p [%X{traceId:-},%X{spanId:-}]`），
并装 `SLF4JBridgeHandler.removeHandlersForRootLogger()` + `install()`，让 `LoggingSpanExporter` 的输出
走 logback 而不是 JUL 自己那套格式。`application.yml` 里那条 `logging.pattern.level` 保留（Boot 用它配级别格式）。

**② `ObservabilityAutoConfiguration`：加一个控制台出口**

- 新增属性 `claw4j.observability.console-spans`，**默认 `true`**。
- 为 true 时 `builder.addSpanProcessor(SimpleSpanProcessor.create(LoggingSpanExporter.create()))`。
- **`SinkConfiguredCondition` 要放宽**：现在 provider 只在「配了 OTLP 或 Langfuse」时存在，
  于是「只想在控制台看 span、一个远端都不配」的部署会被判成没有出口、连 traceId 都没有。
  条件改成「三者任一」：`exporting()` / `langfuse().exporting()` / `consoleSpans()`。
- 那条「观测已开但没有配出口」的 WARN 跟着改判据，否则控制台出口会让它变成一句假警报。

**③ 两处埋点**

- `EmbeddingAutoConfiguration`：把 `ObservationRegistry` 传进 `OpenAiEmbeddingModel.builder()`。
  给的是现成能力，模型名与 token 由 Spring AI 的 embedding observation 自己写。
- `KnowledgeRetrievalPipeline`：在 `claw4j.rag.retrieve` 上补 `claw4j.rag.scores`
  （前 5 条分数，逗号分隔、两位小数）与 `claw4j.rag.collection`（单库部署，取固定值/表名）。

**不做的**：不写自己的 span 格式化器（用户已选官方 exporter）；不改 span 名去迎合样本
（`chat-client` → `spring_ai chat_client` 这种改名会同时改掉 Jaeger 里已有的查询口径）；
不动 `application.yml` 的日志级别。

## TDD 用例清单

| 判什么行为 | 用例名 | 先红的样子 |
| --- | --- | --- |
| 只开控制台、一个远端都不配时 provider 仍然建 | `ConsoleSpanExportTest#consoleOnlyDeploymentStillBuildsAProvider` ✅ | `SinkConfiguredCondition` 退回只看 `exportingAny()` → 红（provider 不存在） |
| span 结束时真的往控制台送了一条，且带得出 span 名 | `ConsoleSpanExportTest#everySpanEndsUpInTheConsoleExporter` ✅ | 不挂 `SimpleSpanProcessor(LoggingSpanExporter)` → 捕获到 0 条 |
| 关掉开关就一条都不送、也不建 provider | `ConsoleSpanExportTest#consoleSpansCanBeTurnedOff` ✅ | 默认值写成关时这条仍绿（它本就断言"没有"），所以配的是第一条与第二条一起红 |
| 默认是开 | `ObservabilityConfigBindingTest#consoleSpansAreOnByDefault` ✅ | `consoleSpans = consoleSpans != null && consoleSpans` → 红 |
| 向量模型拿得到容器里的观测注册表 | `EmbeddingObservationTest#embeddingModelTakesTheRegistryFromTheContainer` ✅ | 去掉 `.observationRegistry(...)` → 拿到 NOOP，红 |
| 容器里没有注册表时退成 NOOP，不炸 | `EmbeddingObservationTest#missingRegistryDoesNotBreakTheWireUp` ✅ | 把 `getIfAvailable(() -> NOOP)` 改成 `getIfAvailable()` → 传 null，红 |
| 检索 span 带上前 5 段分数 | `KnowledgeRetrievalTest#retrievalSpanCarriesTheScoreDistribution` ✅ | 不写 `claw4j.rag.scores` → 捕获为空，红 |

复核：2026-12-01 `./mvnw -o clean verify` 全绿——1104 用例（原 1097 + 本票新增 7），失败 0 / 错误 0 / 跳过 0。
反例各做一次，每次都只有对应的那条红：不挂出口（两条红：provider 与 span 行）、默认值改关（binding 那条红）、
去掉 `observationRegistry`（embedding 那条红）、不写 `scores`（检索那条红）。

## 实现时发现的三处，票面已按实际改

1. **既有用例必须改**：`ObservabilityTest#tracingIsOffUntilAnEndpointIsConfigured` 原本断言
   「开着但没端点 → 不建 provider」。控制台默认开之后这条判据本身就不成立了，现在显式加
   `console-spans=false` 再断言——守的仍是「一个出口都没有才不建」，不是「没配端点就不建」。
2. **`collection` 没有对应物**：我们是单库部署，`claw4j_rag.vector_store` 一张表，没有 collection 概念。
   不编一个假值，只补 `scores`。
3. **`logback-spring.xml` 不是照搬格式**：Boot 的默认版式由两个 `include` 带进来，这一份只多做一件事——
   给 `LoggingSpanExporter` 那个 logger 挂一条独立的 `SPAN_CONSOLE` appender，让 span 行与业务日志
   在形状上分得开，也能单独调级。

## 缺口

- **样本形状对不上**：官方 exporter 打的是 `'名字' : traceId spanId [tracer: …] AttributesMap{…}`，
  没有 `[210ms]` 括注、也没有 `status=OK` 简写。要那个形状只能自写 `SpanProcessor`（ADR-0054 的方案 B）。
- **`tokens=11` 未必有**：embedding 的 token 数取决于供应商响应给不给 usage。给才有，没有不编。
- **`total_tokens`**：OTel GenAI 约定里没有 total，是 input + output 相加，本票不加派生属性。
- **默认开 = 日志量翻几倍**：一轮对话三十来条 span，记在 ADR-0054 的代价一节。

## 验收

- 上表七条各按「先红的样子」红一次，再回绿。✅
- `./mvnw -o clean verify` 全绿；`scripts/check-ticket-cases.sh` 通过。
- 起一次实例（`--claw4j.observability.enabled=true`，不配 endpoint）实测：一轮对话 **61 行** span，
  形如 `20:12:57.747  INFO span 'chat deepseek-flash' : <traceId> <spanId> INTERNAL [tracer: …] AttributesMap{…}`。
  traceId 在正文里（exporter 自己打的），不再重复放在前缀——外层 span 结束时 MDC 已恢复成空，
  放前缀会得到一对空方括号。
