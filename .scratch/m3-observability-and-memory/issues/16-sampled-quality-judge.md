# 16: 1% 采样的相关性评估，双出口（Langfuse Scores + OTel 事件）

**Status:** open

**What to build:** 对 1% 的轮次，用 Spring AI 自带的 `RelevancyEvaluator` 让 utility 模型判一次
「答案有没有回答问题」，结果写两处：Langfuse 的 Scores（界面能按分数筛/看趋势）和 OTel 事件
`gen_ai.evaluation.result`（标准名）。**异步**，不拖慢回答。

## 一、事实（2026-11-30 查证，源码与实测）

**评估器**（`spring-ai-client-chat:2.0.2`，`org.springframework.ai.chat.evaluation`，读过 sources jar）：

- `RelevancyEvaluator` 只接 `ChatClient.Builder`，不接 `ChatModel`。默认模板三个占位
  `{query}` `{response}` `{context}`，回答 YES/NO → `score` = 1 或 0。
- 它的 `feedback` **恒为空串**、`metadata` 恒空 map。所以 `gen_ai.evaluation.explanation`
  这一条**写不了**，不是忘了写。
- `FactCheckingEvaluator` 的 `score` **恒为 0**（源码：`new EvaluationResponse(passing, "", …)`），
  只有 `isPass`。用它评分等于伪造一个数——这一票不用它。

**标准**（`semantic-conventions-genai/docs/gen-ai/gen-ai-events.md`，Development 状态）：

- 事件名 MUST 是 `gen_ai.evaluation.result`；属性 `gen_ai.evaluation.name`（Required）、
  `gen_ai.evaluation.score.value`（double）、`gen_ai.evaluation.score.label`（string，示例值正是
  `relevant` / `not_relevant`）、`gen_ai.evaluation.explanation`、`gen_ai.response.id`。
- 原文：「This event SHOULD be parented to GenAI operation span being evaluated when possible
  or set `gen_ai.response.id` when span id is not available.」

**发事件的手段**：OTel 1.68 里没有 `io.opentelemetry.api.events.EventEmitter`（`javap` 报 class not found），
事件走 logs API——`Logger.logRecordBuilder().setEventName(...)`（`LogRecordBuilder` 上这个 default 方法在）。

**依赖**：`opentelemetry-exporter-otlp:1.68.0` 的 jar 里**已经含**
`io/opentelemetry/exporter/otlp/http/logs/OtlpHttpLogRecordExporter`，`opentelemetry-sdk-logs:1.68.0`
也在本地 m2。加 logs 出口**不需要联网**，`-o` 照样能构建。

**但没有接收方**（三个都当场试过）：

| 端点 | 结果 |
| --- | --- |
| Jaeger `:4318/v1/logs` | 404（它只收 traces，`/v1/traces` 是 200） |
| langfuse-lite `:3000/api/public/otel/v1/logs` | 501，正文写着 "langfuse-lite does not implement POST …/v1/logs" |
| Langfuse 官方文档 | 只写 traces，Collector 示例的 pipelines 也只有 traces |

**Scores API**：`POST /api/public/scores`。lite 的 400 原文依次是 `name is required` →
`value is required` → `Provide exactly one of the following: traceId (with optional observationId),
sessionId or datasetRunId`。补上 `traceId` 就 200 返回 id。`dataType` 不传默认 numeric，
BOOLEAN 时 value 必须 1/0。

**Langfuse Java SDK**：74★，Maven 最后 0.3.0（2026-08-24）。按 AGENTS.md 的四道筛，
< 500★ 只能当参考实现——**不引**。我们只需要一个 POST，用 `spring-web:7.0.10` 的 `RestClient`
（`dependency:tree` 查过，已在 claw4j-agent 的 compile classpath，零新依赖）。

## 二、方案

1. **触发点**：`ChatClientAgentPort` 回答完成后各一处（`answer` 的非流式分支、`streamInLane` 的收尾）。
   调 `QualityEvaluation.maybeEvaluate(query, answer, traceId)`。
   - **必须有 traceId**：没有 trace 就没有可挂的 trace，Scores 无落点。取不到就跳过，不造假 traceId。
   - 答案空 / 问题空不评（空答已经在票 15 记了指标，不再评一次）。
2. **采样**：`ThreadLocalRandom.nextDouble() < sampleRatio`，默认 **0.01**。
3. **judge**：`RelevancyEvaluator.builder().chatClientBuilder(ChatClient.builder(utilityModel))`
   + 一个只判相关性的模板（只用 `{query}` `{response}`，**不引 `{context}`**）。
   不给 context 意味着判的是 Ragas 定义的 answer-relevancy，**不是** faithfulness——
   忠实度要检索原文，见缺口。
   - 模型取 `ModelRole.utility`（它就是"用户看不见的短任务"，不新开角色）；
     `ModelRoles.Disabled` 时跳过并计数，不报错。
4. **异步**：`ObjectProvider<AsyncTaskExecutor>`（Boot 的 `applicationTaskExecutor`）。
   拿不到就不评——**不自己 new 线程池**（AGENTS.md：执行类能力用现成实现）。
5. **出口一 · Langfuse Scores**：复用 `ObservabilityProperties.Langfuse` 的
   endpoint / publicKey / secretKey，`RestClient` 发
   `{traceId, name: "relevance", value: 0|1, dataType: "BOOLEAN"}`。
6. **出口二 · OTel 事件**：logs 管道，`setEventName("gen_ai.evaluation.result")`，
   属性按上面的标准名，`setContext` 用**原 span 的 Context**（这样 traceId/spanId 能对回那一轮）。
   出口地址单独一条 `logs-endpoint`，**默认空 = 不发**：今天没有一个后端收 logs，
   默认往里发等于每个部署都白开一条队列。
7. **失败不冒泡**：评估或上报抛错只让 `claw4j.quality.failed` 加 1，不影响这一轮。

## 三、裁决

**no ADR needed**：不改行为、不改公开契约、不加依赖；删掉这几处即回退。

但这一票**新增三个配置项**，按 AGENTS.md 属于「先问再动」，所以票面列出来等人拍：

| 配置项 | 默认 | 作用 |
| --- | --- | --- |
| `claw4j.observability.quality.enabled` | `false` | 总开关。关着时一次 judge 都不调 |
| `claw4j.observability.quality.sample-ratio` | `0.01` | 采样率 |
| `claw4j.observability.logs-endpoint` | 空 | OTel 事件的出口；空 = 不发 |

## 四、TDD 用例清单

| 判什么行为 | 用例名 | 先红的样子 |
| --- | --- | --- |
| 采样率为 0 时一次 judge 都不调 | `QualityEvaluationTest#zeroRatioNeverJudges` | ❌ 类还不存在 |
| 命中采样时调一次 judge，得到 0 或 1 | `QualityEvaluationTest#sampledTurnProducesBinaryScore` | ❌ 同上 |
| judge 抛错不外抛，只让失败计数加一 | `QualityEvaluationTest#judgeFailureIsCountedNotThrown` | ❌ 同上 |
| 没有 utility 模型时跳过并计数，不报错 | `QualityEvaluationTest#skippedWithoutUtilityModel` | ❌ 同上 |
| Scores 报文带 traceId、name、0/1 与 BOOLEAN 类型 | `LangfuseScoreReporterTest#scoreCarriesTraceIdAndDataType` | ❌ 同上 |
| 事件名与四个属性名逐字对得上标准 | `EvaluationEventTest#eventFollowsSemconvNames` | ❌ 同上 |

复核：`./mvnw -o clean verify`（收票时填实际结果）。

## 五、缺口（不勾进验收）

- **忠实度 / 幻觉检测不做**：要判「答案有没有超出检索原文」，得先把检索到的段落按 traceId 存一份
  （`KnowledgeRetrievalPipeline` 是唯一入口，但那是票 15 之后的事）。这一票只判相关性。
- **只挂 trace 级，不挂 observation 级**：Scores 的 `observationId` 要 ChatModel span 的 spanId，
  得再加一个桶，不值当。
- **OTel 事件今天没有消费者**：Jaeger 与 langfuse-lite 都不收 logs。代码按标准发，
  验证方式是用一个临时 HTTP 监听器核对 wire format；真要用得等到有 collector / Loki 那类后端。
- **阈值与告警**：不做。与票 15 同一条理由。
- **真 Langfuse 自托管**：本机 Docker 只有 7.7GiB，官方建议 16GiB，起不来。
