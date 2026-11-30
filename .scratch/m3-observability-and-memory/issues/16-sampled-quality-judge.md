# 16: 1% 采样的质量评估，双出口（Langfuse Scores + OTel 事件）

**Status:** resolved

**What to build:** 对 1% 的轮次异步跑两个判定——**相关性**（答案有没有回应问题）与**忠实度**
（答案有没有超出检索原文）——结果写两处：Langfuse Scores（界面能按分数看趋势）+ OTel 事件
`gen_ai.evaluation.result`（标准名）。不拖慢回答。

## 一、事实（2026-11-30 查证，源码与实测）

**评估器**（`spring-ai-client-chat:2.0.2`，`org.springframework.ai.chat.evaluation`，读过 sources jar）：

- `RelevancyEvaluator` 只接 `ChatClient.Builder`。默认模板三个占位 `{query}` `{response}` `{context}`，
  回答 YES/NO → `score` = 1 或 0。`feedback` 与 `metadata` 恒空，`gen_ai.evaluation.explanation` 写不了。
- `FactCheckingEvaluator` 的 `score` **恒为 0**（源码 `new EvaluationResponse(passing, "", …)`），
  只有 `isPass` 是真的。要用它的判定就得自己映射成 1/0——这是取值不是实现，但票面得写明。
- 两个评估器的语义都不是「答 vs 问」：`RelevancyEvaluator` 判「response 与 context 一致」，
  `FactCheckingEvaluator` 判「claim 被 document 支持」。所以相关性必须换模板（只引 `{query}` `{response}`），
  否则它和忠实度是同一件事判两遍。

**检索原文不用自己存**（`spring-ai-rag:2.0.2` 源码，`RetrievalAugmentationAdvisor`）：

- `before()` 里有 `context.put(DOCUMENT_CONTEXT, documents)`，常量 `DOCUMENT_CONTEXT = "rag_document_context"`；
  `after()` 把它写进 **`ChatResponse.metadata`**。非流式的 `ChatResponse.getMetadata().get("rag_document_context")`
  就是这一轮注入的 `List<Document>`。
- 同一个 `before()` 里 `Query.context` 是从 `chatClientRequest.context()` 复制的，所以 `executionId` 也在里面
  （`HybridDocumentRetriever` 从同一个 context 取 `principal` 就是这条通路）。

**标准**（`semantic-conventions-genai/docs/gen-ai/gen-ai-events.md`，Development）：

- 事件名 MUST 是 `gen_ai.evaluation.result`；属性 `gen_ai.evaluation.name`(Required)、
  `gen_ai.evaluation.score.value`(double)、`gen_ai.evaluation.score.label`(string，
  示例值里有 `relevant`/`not_relevant`/`pass`/`fail`)、`gen_ai.evaluation.explanation`、`gen_ai.response.id`。
- 原文：「This event SHOULD be parented to GenAI operation span being evaluated when possible
  or set `gen_ai.response.id` when span id is not available.」→ **分数挂 generation,不挂 trace**。

**发事件的手段**：OTel 1.68 没有 `io.opentelemetry.api.events.EventEmitter`（`javap` class not found），
走 logs API 的 `Logger.logRecordBuilder().setEventName(...)`。

**依赖**：`opentelemetry-exporter-otlp:1.68.0` 已含 `http/logs/OtlpHttpLogRecordExporter`，
`opentelemetry-sdk-logs:1.68.0` 在本地 m2。加 logs 出口**不联网**。`spring-web:7.0.10` 在
claw4j-agent 的 compile classpath（`dependency:tree` 查过），Scores 用一个 `RestClient`。

**今天没有消费者**（三个都当场试过）：Jaeger `/v1/logs` → 404（只收 traces）；
langfuse-lite `/v1/logs` → 501（实现里明写不支持）；Langfuse 官方文档只写 traces。
所以事件出口单独一条配置，**默认空 = 不发**；代码与报文格式按标准做全，验证用一个临时 HTTP 监听器。

**Scores API**：`POST /api/public/scores`，必填 `name` + `value`，且必须给 `traceId`（可带
`observationId`）/ `sessionId` / `datasetRunId` 之一（lite 的 400 原文："Provide exactly one of the following…"）。
`dataType` 不传默认 numeric；BOOLEAN 时 value 必须 1/0。

**Langfuse Java SDK**：74★、Maven 最后 0.3.0（2026-08）。四道筛 < 500★ 只能当参考实现——不引。

## 二、方案

1. **触发点**：`ChatClientAgentPort` 两处——`answer()` 的非流式分支、`streamInLane()` 的收尾。
   调 `QualityEvaluation.maybeEvaluate(query, answer, executionId, traceId, spanId, documents)`。
   - 没有 traceId 就不评（Scores 无处可落，不造假 id）。
   - 没有 spanId 就退成 trace 级（事件与 score 都还能挂）。
   - 问题或答案 trim 后为空不评（空答已在票 15 记了指标）。
2. **采样**：`ThreadLocalRandom.nextDouble() < sampleRatio`，默认 0.01。
3. **两项判定**（同一轮、同一份证据，一次异步任务里跑完）：
   | 项 | 评估器 | 输入 | 分数 | label |
   | --- | --- | --- | --- | --- |
   | 相关性 | `RelevancyEvaluator` + 自定义模板（只引 `{query}` `{response}`） | 问 + 答 | 1/0 | `relevant` / `not_relevant` |
   | 忠实度 | `FactCheckingEvaluator` | 答 + 检索原文 | `isPass` → 1/0 | `pass` / `fail` |
   - 忠实度只在**拿得到 documents 时**判。非流式从 `ChatResponse.getMetadata().get(DOCUMENT_CONTEXT)` 取；
     流式那条链手上是 `Flux<String>`，documents 见缺口。
   - 模型取 `ModelRole.utility`（"用户看不见的短任务"，不新开角色）；`ModelRoles.Disabled` 时跳过并计数。
4. **异步**：`ObjectProvider<AsyncTaskExecutor>`（Boot 的 `applicationTaskExecutor`）。拿不到就不评——
   不自己 new 线程池。
5. **spanId 从哪来**：`LlmContentObservationHandler` 的 ChatModel `onStop` 里那个 span 就是 generation，
   按 `executionId` 记进一个 TTL 桶（与 `FirstChunkTimes` 同款，10 分钟）。
6. **出口一 · Langfuse Scores**：复用 `ObservabilityProperties.Langfuse` 的 endpoint/publicKey/secretKey，
   `RestClient` 发 `{traceId, observationId, name, value, dataType: "BOOLEAN"}`。两个分两条 score。
7. **出口二 · OTel 事件**：logs 管道，`setEventName("gen_ai.evaluation.result")`，属性按标准名，
   `setContext` 用原 span 的 Context（traceId/spanId 对得回那一轮）。
8. **失败不冒泡**：评估或上报抛错只让 `claw4j.quality.failed` 加 1。

## 三、裁决

**no ADR needed**：不改行为、不改公开契约、不加依赖；删掉这几处即回退。

新增三个配置项（按 AGENTS.md「先问再动」，列出来等人拍）：

| 配置项 | 默认 | 作用 |
| --- | --- | --- |
| `claw4j.observability.quality.enabled` | `false` | 总开关。关着时一次 judge 都不调 |
| `claw4j.observability.quality.sample-ratio` | `0.01` | 采样率 |
| `claw4j.observability.logs-endpoint` | 空 | OTel 事件出口；空 = 不发 |

不按「相关性 / 忠实度」各配一个开关：两项共用同一份证据、同一次异步任务，拆开只会让人以为可以不配套。

## 四、TDD 用例清单

| 判什么行为 | 用例名 | 先红的样子 |
| --- | --- | --- |
| 采样率为 0 时一次 judge 都不调 | `QualityEvaluationTest#zeroRatioNeverJudges` ✅ | ❌ 类不存在 |
| 命中采样时两项各得一个 0/1 分 | `QualityEvaluationTest#sampledTurnScoresBothJudges` ✅ | ❌ 同上 |
| 没有 documents 时只判相关性，不判忠实度 | `QualityEvaluationTest#withoutDocumentsOnlyRelevanceRuns` ✅ | ❌ 同上 |
| judge 抛错不外抛，只让失败计数加一 | `QualityEvaluationTest#judgeFailureIsCountedNotThrown` ✅ | ❌ 同上 |
| 没有 utility 模型时跳过并计数，不报错 | `QualityEvaluationTest#skippedWithoutUtilityModel` ✅ | ❌ 同上 |
| Scores 报文带 traceId、observationId、0/1 与 BOOLEAN | `QualityEvaluationTest#scoreCarriesTraceAndObservation` ✅ | ❌ 同上 |
| 事件名与四个属性名逐字对得上标准 | `QualityEvaluationTest#eventFollowsSemconvNames` ✅ | ❌ 同上 |

**落在哪**：一个测试文件（`QualityEvaluationTest` 7 条：5 条判得对不对、2 条发得对不对；2026-11-30 把 `QualityReportTest` 并了进来，两半守的是同一功能的两端），
agent 的文件数从 18 到 20，正好等于 `verify.sh` 的上限（用户同日把它从 14 抬到 20）。

复核：2026-11-30 `./mvnw -o clean verify`（带 `.env`）11 模块全绿。中途 `SlackFlowTest` 挂过一次
（等真模型回答超过它自己 90 秒的等待上限），单独跑 47.8 秒通过，重跑全量也通过——是那条用例本来就
依赖外部模型延迟，与本票无关。

## 五、缺口（不勾进验收）

- **流式不判忠实度**：`streamInLane` 用 `.stream().content()` 拿的是 `Flux<String>`，
  documents 在 `ChatClientResponse.context()` 里但被转换丢掉了。要判得把整条链换成
  `.stream().chatClientResponse()`，那是改流式主路径，单独一件。
- **OTel 事件今天没有消费者**：Jaeger 与 langfuse-lite 都不收 logs。代码按标准发，
  验证靠临时 HTTP 监听器核对报文；真要用得等 collector / Loki 那类后端。
- **explanation 写不了**：两个评估器都不给解释文本（源码里就是空串），不编造。
- **一个回答只当一个 claim**：`FactCheckingEvaluator` 的 prompt 把整段回答当 claim，
  长回答里只要有一部分没被支持就会判 fail。要细到句得自己切分——那是自己实现评估，不做。
- **阈值与告警**：不做。与票 15 同一条理由。
- **真 Langfuse 自托管**：本机 Docker 只有 7.7GiB，官方建议 16GiB。
