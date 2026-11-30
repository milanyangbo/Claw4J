# 14: Langfuse 的 completion_start_time：把首块时间写到 generation 上

**Status:** resolved

**What to build:** 票 13 留下的那条缺口——流式时已经发了首 chunk 的**指标**
（`gen_ai.client.inference.time_to_first_chunk`），但 Langfuse 界面里 generation 的
`completion_start_time` 一列仍是 NULL，看不出首字延迟。这一票把它补上。

## 一、事实（2026-11-30 查证）

- Langfuse 的 OTel 映射认 `langfuse.observation.completion_start_time`（ISO 8601 时间戳），
  落到 observation 表的 `completion_start_time`；`langfuse-lite` 的表里这一列存在，补之前全为 NULL。
- **OTel 标准里没有这个属性**（GenAI 语义约定不定义 completion start time 的属性；
  标准只有 `gen_ai.client.inference.time_to_first_chunk` 这个指标）。所以这一条是 **Langfuse 的映射**，
  不是标准，写进票里免得以后被当成标准去核对。
- `ChatModelObservationContext` 没有首字字段（`javap` 查过：只有 `isStreaming()` 与 builder 的
  prompt/provider/streaming），所以只能由我们自己往 context 里塞。

## 二、方案：两条路走不通，第三条成了

**① Reactor Context 传（否）。** 想法是在业务侧的 `doOnNext` 里从 Reactor Context 取 ChatModel 的
observation，直接往它 context 里写。实测不成立：`contextWrite` 只对**上游**可见。探针输出
（`/tmp/ctxprobe`）：

```
A. inner(上游)           sees: Context2{k2=chatClientObs, k=chatModelObs}
B. middle(下游于contextWrite) sees: Context1{k2=chatClientObs}
```

业务侧在最下游，读到的永远是 chat_client 那条。

**② `MeteredChatModel` 里读（否）。** 它夹在 ChatClient 与 `OpenAiChatModel` 之间，本以为是
「刚好能读到 generation」。按上面的探针，它同样在 `contextWrite` 的下游，读到的还是 chat_client。
另外 `ChatOptions` / `Prompt` 都没有 metadata 可挂，这条也不通。

**③ `Observation.Context` 的 `parentObservation` 链（成）。** 这是显式挂的，与 scope 开没开无关。

## 三、实现

1. `claw4j-agent` 新增 `FirstChunkTimes`：`executionId → 首块时刻` 的静态桶。
   - **不能按请求结束清**：实测流式下 ChatClient 的 `onStop` 早于 ChatModel 的 `onStop`，
     一停就清会让正要写的那一次读到 `null`（第一版就是这么栽的）。改成写入时顺手丢掉 10 分钟前的条目。
2. `ChatClientAgentPort.streamInLane`：首块回调里 `FirstChunkTimes.mark(executionId)`。
3. `LlmContentObservationHandler`：
   - ChatModel 的 `onStart`：沿 `parentObservation` 链往上找第一个 `ChatClientObservationContext`，
     从它的请求上下文取 `EXECUTION_ID`，存进自己的 context。
     **不能改用 `tracer.currentSpan()`**：流式时 chat_client 的 scope 在返回 Flux 时就关了，
     ChatModel 订阅时当前 span 是一个中间层（实测叫 `stream`），对不上。
   - ChatModel 的 `onStop`：`FirstChunkTimes.of(executionId)` 有值就写
     `langfuse.observation.completion_start_time`（`Instant.toString()` 就是 ISO 8601）。
     没值不写——写一个编出来的时刻比空着更坏。

**为什么用父链而不是退一步「只写指标」**：指标回答「TTFT 的分布」，Langfuse 的界面回答「这一轮等了多久」，
后者要的是 observation 上的一个时间点，两者不能互相替代。

## 四、裁决

**no ADR needed**：只多一个属性映射与一个进程内的小桶，不加依赖、不改模块边界、不动公开契约；
删掉这三处改动即可回退。与票 09/13 同一类。

## 五、TDD 用例清单

| 判什么行为 | 用例名 | 结果 |
| --- | --- | --- |
| 首块时刻写到 generation 上，是 ISO 8601 | `GenAiMetricsTest#completionStartTimeBecomesLangfuseAttribute` | ✅ |
| 没收到任何分块就不写（不编时刻） | `GenAiMetricsTest#noFirstChunkMeansNoCompletionStart` | ✅ |

复核：2026-11-30 `./mvnw -o clean verify` 全绿（11 个模块）；`GenAiMetricsTest` 6/6。
反例验过：把 `tagCompletionStart` 的写出条件改成恒假，只有第一条红，其余 5 条绿。

## 六、端到端实测（2026-11-30，双出口 + lite）

一轮 `/api/chat/stream`（用户 `tt6`）：

```
name                 type        completion_start_time        start_time
chat deepseek-flash  GENERATION  2026-11-30T00:50:26.088577Z  00:50:25.507
```

首字约 **0.58s**（`completion_start_time - start_time`）。同一轮的 Jaeger 上，这条 generation 的
`langfuse.observation.completion_start_time` 也是同一个值——两个出口一致。

补之前同一查询里这一列是空的（票 13 的记录里写着）。

## 七、缺口（不勾进验收）

- **非流式（`call`）不写这个属性**：没有「首块」。Langfuse 对非流式用 `endTime` 就够了。
- **首块不一定是「首字」**：模型可能先回一个空 delta。Langfuse 的语义是「completion 开始」，
  与指标 `time_to_first_chunk` 同源，两者对得上。
- **父链查找有层数上限（64）**：实测 advisor 链一层就有 10 个以上；超过这个数说明结构变了，
  那时会退回「不写」，不会写错。
