# 14: Langfuse 的 completion_start_time：把首块时间写到 generation 上

**Status:** resolved

**What to build:** 票 13 留下的那条缺口——流式时已经发了首 chunk 的**指标**
（`gen_ai.client.inference.time_to_first_chunk`），但 Langfuse 界面里 generation 的
`completion_start_time` 一列仍是 NULL，看不出首字延迟。这一票把它补上。

## 一、事实（2026-11-30 查证）

- Langfuse 的 OTel 映射认 `langfuse.observation.completion_start_time`（ISO 8601 时间戳），
  落到 observation 表的 `completion_start_time`；`langfuse-lite` 的表里这一列存在且当前全为 NULL。
- **OTel 标准里没有这个属性**（GenAI 语义约定不定义 completion start time 的属性；
  标准只有 `gen_ai.client.inference.time_to_first_chunk` 这个指标）。所以这一条是 **Langfuse 的映射**，
  不是标准，写进票里免得以后被当成标准去核对。
- `ChatModelObservationContext` 没有首字字段（`javap` 查过：只有 `isStreaming()` 与 builder 的
  prompt/provider/streaming），所以只能由我们自己往 context 里塞。

## 二、为什么不能写在 `ChatClientAgentPort` 里

那里已经算出了首块时间（`firstChunkAt`），但拿不到 generation 的 observation：

- Spring AI 的 `OpenAiChatModel.internalStream` 用
  `contextWrite(ctx -> ctx.put(ObservationThreadLocalAccessor.KEY, chatModelObs))`（key 是
  Micrometer 公开常量 `"micrometer.observation"`）；
- `DefaultChatClient$DefaultStreamResponseSpec` 用**同一个 key** 放它自己那条 chat_client 的 observation；
- Reactor 的语义是 contextWrite 对**下游**可见、下游覆盖上游。业务侧（`content().doOnNext`）在最下游，
  读到的必然是 **chat_client** 的 observation，不是 generation 的。写到它上面，Langfuse 不会当 TTFT。

## 三、方案：落在 `MeteredChatModel`

链路是 `ChatClient → ModelRouter → MeteredChatModel → OpenAiChatModel`。`MeteredChatModel` 的
`doOnNext` 位于 `OpenAiChatModel` 的**下游**、`ChatClient` 的**上游**，所以用
`transformDeferredContextual` 从 Reactor Context 里读到的正是 **ChatModel 的** observation。

1. `claw4j-model` 新增 `io.github.claw4j.model.observation.CompletionStartTime`：一个 context key
   常量 + `stamp(Observation)`（首块调用）。放 model 模块是因为写入点在 `MeteredChatModel`，
   而读取点在 agent 模块的 handler——两边共用一个 key，只能放在两者都依赖的模块。
2. `MeteredChatModel.stream`：`transformDeferredContextual` 取 context 里的 observation，
   首块时 `context.put(KEY, Instant.now())`。用 `AtomicBoolean` 保证只写第一次。
3. `LlmContentObservationHandler.onStop`（ChatModel 分支）：读到时间戳就
   `span.tag("langfuse.observation.completion_start_time", instant.toString())`——`Instant.toString()`
   就是 ISO 8601（`2026-11-30T00:34:38.123Z`）。没有就不写，不编一个。

**取值只在 Langfuse 出口真开着时才写**（与 `langfuse.*` 其余键同一个开关），避免给 Jaeger 塞一堆
它不认识的键。

## 四、裁决

**no ADR needed**：只多一个属性映射，不加依赖、不改模块边界、不动公开契约；删掉这三处改动即可回退。
与票 09/13 同一类。

## 五、TDD 用例清单

| 判什么行为 | 用例名 | 先红的样子 |
| --- | --- | --- |
| 首块到达时把时间戳放进 ChatModel 的 observation context | `MeteredChatModelTest#firstChunkStampsCompletionStart` | ❌ 现在 context 里没有任何写入 |
| 多块只记第一次，后续块不覆盖 | `MeteredChatModelTest#completionStartStampedOnce` | ❌ 无从谈起 |
| handler 把它写成 ISO 8601 的 `langfuse.observation.completion_start_time`；没值就不写 | `GenAiMetricsTest#completionStartTimeBecomesLangfuseAttribute` | ❌ 现在只有 cost，没有这个键 |

## 六、缺口（不勾进验收）

- 非流式（`call`）没有「首块」，不写这个属性——Langfuse 对非流式用 `endTime` 就够了，这是预期。
- 首块不一定是「首字」（模型可能先回一个空 delta）。Langfuse 的语义就是「completion 开始」，
  与指标 `time_to_first_chunk` 同源，两者会对齐。
