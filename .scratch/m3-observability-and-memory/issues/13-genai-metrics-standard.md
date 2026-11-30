# 13: LLM 指标按 OTel GenAI 标准补齐（token、时长、TTFT、成本）

**Status:** resolved

**What to build:** 不升级 Langfuse（继续 lite）。在代码侧把 LLM 指标换成 OTel GenAI 语义约定的标准名与单位，
补上标准里有、我们没发的三项（推理时长、首 chunk 时间、token 分布），成本按 Langfuse 的映射写。
服务侧聚合用 `/actuator/metrics` 临时看。

## 一、标准对照（2026-11-30 查证，来源 `open-telemetry/semantic-conventions-genai`）

| 要什么 | 标准名 | 类型 / 单位 | 我们现在 |
| --- | --- | --- | --- |
| 输入 token | `gen_ai.client.inference.usage.input_tokens` | Counter / `{token}` | `gen_ai.client.token.usage`（旧名，已不在标准文档里） |
| 输出 token | `gen_ai.client.inference.usage.output_tokens` | Counter / `{token}` | 同上 |
| 输入 token 分布 | `gen_ai.client.inference.operation.input_tokens` | Histogram / `{token}` | 同上 |
| 输出 token 分布 | `gen_ai.client.inference.operation.output_tokens` | Histogram / `{token}` | 同上 |
| 推理时长 | `gen_ai.client.inference.duration` | Histogram / `s` | 只有 Spring AI 的 `gen_ai.client.operation`（**非标准名**） |
| 首 chunk | `gen_ai.client.inference.time_to_first_chunk` | Histogram / `s` | `claw4j.stream.first_chunk_ms`（自造） |
| 成本 | **标准里没有** | — | 无。Langfuse 认 `gen_ai.usage.cost`（Langfuse 映射，不是 OTel 标准） |
| 错误率 | span status / `error.type` | — | 已有（lite 里 `level=ERROR` 33 条） |

必填属性：`gen_ai.operation.name=chat`、`gen_ai.provider.name=deepseek`、`gen_ai.token.modality=text`
（usage 计数器要求）。`deepseek` 在标准枚举里，不是我们编的。

标准 bucket：

- 时间类：`[0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1, 2.5, 5, 10, 30, 60]` 秒
- token 分布：`[1, 4, 16, 64, 256, 1024, 4096, 16384, 65536, 262144, 1048576, 4194304, 16777216, 67108864]`

## 二、方案

1. **token**：`recordTokenUsage` 从旧直方图改成两个 Counter + 两个 Histogram，名字/单位/桶按上表。
2. **时长**：`onStart` 存 `System.nanoTime()`（只对 ChatModel），`onStop` 记
   `gen_ai.client.inference.duration`。Spring AI 的 `gen_ai.client.operation` 照旧发，不动它。
3. **TTFT**：`ChatClientAgentPort` 流式路径已有首 chunk 时间戳，记
   `gen_ai.client.inference.time_to_first_chunk`（Timer，秒）。未收到任何 chunk 不记（标准要求）。
4. **成本**：`ObservabilityProperties` 新增 `pricing`（每模型 `input` / `output`，单位 $/1M tokens），
   `onStop` 算出 USD 写 `gen_ai.usage.cost`。**未配置该模型就不写**——不编 0，也不编估算价。
5. **actuator**：`management.metrics.distribution.percentiles-histogram` + `percentiles` 打开，
   让 P95/P99 能在 `/actuator/metrics/...` 直接读。
6. **质量**：本票不做数据，只留缺口——Langfuse 的质量来自 scores，当前只有离线 eval（68 题 Recall@5），
   把 eval 结果接进来是另一张票。本票不造一个没有数据源的通道。

## 三、TDD 用例清单

| 判什么行为 | 用例名 | 结果 |
| --- | --- | --- |
| token 用量走标准 Counter 名与 `{token}` 单位 | `GenAiMetricsTest#tokenUsageUsesStandardCounters` | ✅ |
| 推理时长进标准 histogram，单位秒 | `GenAiMetricsTest#inferenceDurationUsesStandardName` | ✅ |
| 配了价格写 `gen_ai.usage.cost`，金额 = 输入×输入单价 + 输出×输出单价 | `GenAiMetricsTest#costComesFromConfiguredPricing` | ✅ |
| 未配价格就不写 cost（不编 0） | `GenAiMetricsTest#noPricingMeansNoCost` | ✅ |

复核：2026-11-30 `./mvnw -o clean verify` 全绿（11 个模块）；`GenAiMetricsTest` 4/4。

**测试放哪**：新建 `GenAiMetricsTest`（agent 第 18 个文件）。`ObservabilityTest` 26/26 已满；这组断言
是「指标名与单位是否符合标准」，与 handler 的行为断言不是一回事。

## 四、缺口（不勾进验收）

- **质量（scores）没有数据源**：Langfuse 的质量来自 `scores` 表，我们只有离线 eval，未上报。
- **成本价格要人工配**：默认空；不配就没有 cost，这是刻意的（不编价）。
- **lite 没有看板/告警**：聚合要自己写 SQL；要看板/告警得换真 v4 或上 Prometheus。
- **`gen_ai.client.operation` 仍是 Spring AI 的非标准名**：不改框架实现，我们并行发标准名；
  等 Spring AI 对齐后可删自己那份。
- **Langfuse 的 `completion_start_time` 没写**：首 chunk 的指标有了，但 generation 上这个**属性**
  还是空，Langfuse 里看不出首字延迟。补法是在首 chunk 时把时间塞回 ChatModel 的 observation
  context，由 handler 在 onStop 写；本次没做。

## 五、裁决

**无需 ADR**：只新增标准指标与一组可选配置，不改模块边界、不改公开契约、不引入新依赖。
指标名与单位以 OTel semconv 为准，本票第一节即依据。

## 六、落地记录（2026-11-30）

- `LlmContentObservationHandler`：token 改两个标准 Counter + 两个标准 Histogram（`{token}`、标准桶）；
  新增 `gen_ai.client.inference.duration`（`DistributionSummary`，`baseUnit("s")`、标准桶）；
  新增 `gen_ai.usage.cost`（模型配了价才写）。
- `ChatClientAgentPort`：流式首 chunk 记 `gen_ai.client.inference.time_to_first_chunk`（`baseUnit("s")`，
  只在收到 chunk 时记）。`AgentAutoConfiguration` 注入 `ObjectProvider<MeterRegistry>`。
- `ObservabilityProperties`：新增 `providerName`（默认 `deepseek`，标准枚举里的值）与
  `pricing`（`$/1M tokens`）；`costOf()` 未配价返回空。
- `application.yml`：打开 `percentiles-histogram` 与 `percentiles`（0.5 / 0.95 / 0.99）。
- 文档 L13；测试新建 `GenAiMetricsTest`（4 条），agent 测试文件 17 → 18。

**端到端实测（2026-11-30，双出口 + lite）**：

- `/actuator/metrics/gen_ai.client.inference.usage.input_tokens`：COUNT 17748，`baseUnit={token}`，
  tags 有 `gen_ai.operation.name=chat` / `gen_ai.provider.name=deepseek` / `gen_ai.token.modality=text`。
- `...inference.duration`：COUNT 2，TOTAL 2.557s；`.percentile` 有 `phi=0.5/0.95/0.99`；
  `.histogram` 的 `le` 与标准桶一致；`baseUnit=s`。
- `...time_to_first_chunk`：COUNT 1，15.09s（流式那一轮），`baseUnit=s`。
- Langfuse 里 `chat deepseek-flash` 的 `total_cost=0.00255444`（8874 输入 × 0.28 + 166 输出 × 0.42，
  按占位价算，只为验证链路）。

**仍然空的**：Langfuse 的 `completion_start_time` 还是 NULL——我们发的是**指标**，没有写
`langfuse.observation.completion_start_time` 这个**属性**。要在首 chunk 时把时间塞回 ChatModel 的
observation context，由 handler 在 onStop 写；本次没做，记在缺口里。
