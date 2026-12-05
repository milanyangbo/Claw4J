# 02: 嵌入的用量与语义缓存的命中率

**What to build:** 嵌入两条标准 Histogram（时长、输入 token），语义缓存两个计数器（命中/未命中、
写入）。

**裁决：** [ADR-0071](../../../docs/adr/0071-cost-and-embedding-meters.md) 裁决二、三

**Blocked by:** —

**Status:** resolved

## 做什么

1. **嵌入指标**：`LlmContentObservationHandler` 加 `EmbeddingModelObservationContext` 分支。
   - `supportsContext` 白名单要加这个类型——不加的话 `onStop` 根本收不到它，症状是指标一条不出现、
     也不报错（这次先踩到，红了两条用例才看出来）。
   - `onStart` 现只对 `ChatModelObservationContext` 存 `START_NANOS_KEY`，扩成两种都存。
   - `onStop` 发 `gen_ai.client.embeddings.duration`（Histogram, `s`）与
     `gen_ai.client.embeddings.operation.input_tokens`（Histogram, `{token}`）。
   - `tags()` 增加带 operation 名的重载：chat 是 `chat`、嵌入是 `embeddings`。
2. **不复用 chat 的名字**：标准明确把 `gen_ai.client.operation.duration` 划出 embeddings 之外。
   嵌入只有两条 Histogram、没有 Counter，总量靠 `_sum`。
3. **缓存计数器**：`CacheAutoConfiguration` 里给 `SemanticCache` 包一层
   （`MeasuredSemanticCache`），`get` 按返回空/非空记 `claw4j.semantic_cache.lookups{outcome}`，
   三个 `set` 重载各记一次 `claw4j.semantic_cache.stores`，其余转发。命中判定仍由框架的 `get` 返回决定。
4. **没有注册表就不包**：`MeterRegistry` 为空时返回原对象（与 `ExportHealthSpanExporter.wrap` 同一约定）。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 嵌入 token 走标准专属名与 `{token}` 单位 | `GenAiMetricsTest#embeddingTokensUseTheirOwnMetric` | 指标不存在 | ✅ |
| 嵌入时长走 `gen_ai.client.embeddings.duration`、单位 `s` | `GenAiMetricsTest#embeddingDurationUsesItsOwnName` | 同上 | ✅ |
| 嵌入不发任何 Counter | `GenAiMetricsTest#embeddingHasNoUsageCounter` | 会出现一条自造的 Counter | ✅ |
| 命中记 hit、未命中记 miss | `MeasuredSemanticCacheTest#hitAndMissAreCounted` | 装饰器不存在 | ✅ |
| advisor 走的两参 `get` 也计数 | `MeasuredSemanticCacheTest#contextualLookupIsCountedToo` | 生产上一次都不会记到 | ✅ |
| 三个 `set` 重载都记 store | `MeasuredSemanticCacheTest#storesAreCounted` | 只数其中一个 | ✅ |
| `clear` / `getStore` 转发不改变行为 | `MeasuredSemanticCacheTest#forwardsRemainingMethods` | 包一层把清空吞掉 | ✅ |
| 没有注册表时返回原对象 | `MeasuredSemanticCacheTest#withoutRegistryItIsAPassthrough` | 多一层壳 | ✅ |

复核：2026-12-03 `./mvnw -o -pl claw4j-observability -am -Dtest=GenAiMetricsTest test`（26/26 绿）与
`./mvnw -o -pl claw4j-agent -am -Dtest=MeasuredSemanticCacheTest test`（5/5 绿）。
嵌入那两条只在 `SimpleMeterRegistry` 上验过名字与单位，**没有起实例跑一次真检索**——要确认
`EmbeddingModel` 真的产出了 observation 且被本 handler 收到，得按 `README-testing-capabilities.md`
的 L13 抓一次 `/actuator/prometheus`。

## 缺口

- **`BatchingEmbeddingModel` 合并后的用量看不到**：内层 `OpenAiEmbeddingModel` 每次真实调用发一条
  指标，一次检索被拆成 4 次请求时是 4 条。加起来才是这次检索的总量，而现在只能靠调用方自己加。
- **嵌入没有金额**：价格表没配 `text-embedding-v4`（理由见票 01 缺口第一条：错峰窗口不分模型）。
- **缓存的命中率不含"近似"这一层**：`get` 命中是按相似度阈值判的，指标只知道命中了，
  不知道命中时相似度是多少。要调阈值仍然得进 Redis 看。
- **缓存写失败的计数**：`set` 抛异常时这一轮会报错（框架没有 try/catch），指标上表现为
  "stores 少了一条"，与"没调用"分不开。
