# 01: 成本进指标：钱要能在 Prometheus 上看见

**What to build:** `costOf` 算出金额后，除写 span 属性外再递增一个 Counter
`gen_ai.usage.cost`（单位 `USD`）。

**裁决：** [ADR-0071](../../../docs/adr/0071-cost-and-embedding-meters.md) 裁决一

**Blocked by:** —

**Status:** resolved

## 做什么

1. **计数器**：`LlmContentObservationHandler` 加 `METRIC_COST = "gen_ai.usage.cost"`、baseUnit `USD`，
   在 `recordCost` 里与 `span.tag` 并排递增一次。标签用 `tags(model, false)`——成本不分模态，
   带 `gen_ai.token.modality` 只会把同一个数拆成两行。
2. **没价就不发**：`costOf` 返回空时两个出口都不写。0 会被读成"这一轮免费"，而"不知道单价"
   与"免费"是两件事。为此把原来的 `cost.ifPresent(...)` 改成提前 return——两处共用一个判据，
   不会出现"span 写了、counter 没写"。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 配了价就递增，金额与 span 属性同一个值 | `GenAiMetricsTest#costIsAlsoACounter` | 计数器不存在（`find(...).counter()` 为 null） | ✅ |
| 单位是 `USD`，标签不带 modality | `GenAiMetricsTest#costCounterIsPlainUsd` | baseUnit 为空 | ✅ |
| 没配价时计数器不出现 | `GenAiMetricsTest#noPricingMeansNoCostCounter` | 会出现一条 0 | ✅ |

复核：2026-12-03 `./mvnw -o -pl claw4j-observability -am -Dtest=GenAiMetricsTest test`（26/26 绿）。
Prometheus 里的实际名字应是 `gen_ai_usage_cost_usd_total`（baseUnit 被拼进名字，与 `duration_s` 同理），
这一点只在本机 `SimpleMeterRegistry` 上验过 baseUnit，没起实例抓过 scrape——端到端验法见
`README-testing-capabilities.md` 的 L13。

## 缺口

- ~~**嵌入没有配价，所以嵌入成本仍然是空的**~~ —— 已由 [票 03](03-window-binding.md) 补上：窗口能按
  模型绑定了，`off-peak` 不再误伤通义 embedding，价格表这才填了 `text-embedding-v4`。
- **按模型一个 tag，没有别的维度**：会话、用户、场景都不在这个计数器上（见 spec 的"不做什么"）。
- **峰谷因子在计数器上看不出来**：同一个 token 数在错峰时段金额减半，看起来像"价格改了"。
  查的时候看斜率，不要看绝对值。
- **与 span 属性可能不一致**：span 被采样丢掉时计数器仍在。这是想要的（Counter 答总量、
  span 答单轮），但对账时要先说清用哪一个。
