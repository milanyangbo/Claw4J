# 02: 嵌入的用量与语义缓存的命中率

**What to build:** 嵌入两条标准 Histogram（时长、输入 token），语义缓存两个计数器（命中/未命中、
写入）。

**裁决：** [ADR-0071](../../../docs/adr/0071-cost-and-embedding-meters.md) 裁决二、三

**Blocked by:** —

**Status:** pending

## 做什么

1. **嵌入指标**：`LlmContentObservationHandler` 加 `EmbeddingModelObservationContext` 分支。
   - `onStart` 现只对 `ChatModelObservationContext` 存 `START_NANOS_KEY`，扩成两种都存，
     否则时长算不出来。
   - `onStop` 发 `gen_ai.client.embeddings.duration`（Histogram, `s`，桶与 chat 同一组）与
     `gen_ai.client.embeddings.operation.input_tokens`（Histogram, `{token}`）。
   - 标签把 `OPERATION_NAME` 从常量改成参数：chat 是 `chat`、嵌入是 `embeddings`。
2. **不复用 chat 的名字**：标准明确把 `gen_ai.client.operation.duration` 划出 embeddings 之外，
   并给了专属名。嵌入只有两条 Histogram、没有 Counter，总量靠 `_sum`。
3. **缓存计数器**：`CacheAutoConfiguration` 里给 `SemanticCache` 包一层装饰器
   （`MeasuredSemanticCache`），`get` 按返回空/非空记 `claw4j.semantic_cache.lookups{outcome}`，
   `set` 记 `claw4j.semantic_cache.stores`，其余方法转发。**命中判定仍由框架的 `get` 返回决定**。
4. **没有注册表就不包**：`MeterRegistry` 为空时返回原对象（与 `ExportHealthSpanExporter.wrap`
   同一个约定：观测没开就不该多一层壳）。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 嵌入 token 走标准专属名与 `{token}` 单位 | `GenAiMetricsTest#embeddingTokensUseTheirOwnMetric` | 指标不存在 | ⏳ |
| 嵌入时长走 `gen_ai.client.embeddings.duration`、单位 `s` | `GenAiMetricsTest#embeddingDurationUsesItsOwnName` | 同上 | ⏳ |
| 嵌入的 operation 标签是 `embeddings`（不是 chat） | 同上（断言在同一个用例里） | 标签是 chat | ⏳ |
| 嵌入没有 usage Counter（标准只给了 Histogram） | `GenAiMetricsTest#embeddingHasNoUsageCounter` | 会出现一条自造的 Counter | ⏳ |
| 命中记 hit、未命中记 miss | `MeasuredSemanticCacheTest#hitAndMissAreCounted` | 装饰器不存在 | ⏳ |
| `set` 记一次 store | `MeasuredSemanticCacheTest#storesAreCounted` | 同上 | ⏳ |
| 没有注册表时返回原对象 | `MeasuredSemanticCacheTest#withoutRegistryItIsAPassthrough` | 同上 | ⏳ |

## 缺口

- **`BatchingEmbeddingModel` 合并后的用量看不到**：内层 `OpenAiEmbeddingModel` 每次真实调用发一条
  指标，合并后的总数（一次检索 40 条被拆成 4 次请求）只能靠自己加。要的是"一次检索花了多少"，
  现在还答不了。
- **缓存的命中率不含"近似"这一层**：`get` 命中是按相似度阈值判的，指标只知道命中了，
  不知道命中时相似度是多少。要调阈值仍然得进 Redis 看。
- **缓存写失败的计数**：`set` 抛异常时这一轮会报错（框架没有 try/catch），指标上表现为
  "stores 少了一条"，与"没调用"分不开。
