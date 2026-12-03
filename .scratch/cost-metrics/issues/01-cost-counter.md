# 01: 成本进指标：钱要能在 Prometheus 上看见

**What to build:** `costOf` 算出金额后，除写 span 属性外再递增一个 Counter
`gen_ai.usage.cost`（单位 `USD`）；价格表补 `text-embedding-v4`。

**裁决：** [ADR-0071](../../../docs/adr/0071-cost-and-embedding-meters.md) 裁决一

**Blocked by:** —

**Status:** in progress

## 做什么

1. **计数器**：`LlmContentObservationHandler` 加 `METRIC_COST = "gen_ai.usage.cost"`、baseUnit `USD`，
   在 `recordCost` 里与 `span.tag` 并排递增一次。标签用 `tags(model, false)`——成本不分模态，
   带 `gen_ai.token.modality` 只会把同一个数拆成两行。
2. **没价就不发**：`costOf` 返回空时两个出口都不写。0 会被读成"这一轮免费"，而"不知道单价"
   与"免费"是两件事。
3. **嵌入单价**：`application.yml` 的 `observability.pricing` 加 `text-embedding-v4: input 0.07 /
   cache-read 0.07 / output 0`。出处写在注释里（阿里云百炼价格页 `$0.07`/百万输入 token）。
   输出价必须写 0 而不是省略：`ModelPrice` 的 output 是 `double`，省略会绑成 0 还是报错取决于
   绑定规则，写死一个 0 更明确。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 配了价就递增，金额与 span 属性同一个值 | `GenAiMetricsTest#costIsAlsoACounter` | 计数器不存在（`find(...).counter()` 为 null） | ⏳ |
| 单位是 `USD`，标签不带 modality | 同上（断言在同一个用例里） | baseUnit 为空 | ⏳ |
| 没配价时计数器不出现 | `GenAiMetricsTest#noPricingMeansNoCostCounter` | 会出现一条 0 | ⏳ |
| 嵌入价能算：input 有价、output 为 0 | `GenAiMetricsTest#embeddingPriceHasNoOutputSide` | `costOf("text-embedding-v4", …)` 为空 | ⏳ |

## 缺口

- **按模型一个 tag，没有别的维度**：会话、用户、场景都不在这个计数器上（见 spec 的"不做什么"）。
  要按用户拆就得加 tag，基数随用户数涨——那是另一个裁决。
- **峰谷因子在计数器上看不出来**：同一个 token 数在错峰时段金额减半，看起来像"价格改了"。
  查的时候要看 `gen_ai.usage.cost` 的斜率，不要看它的绝对值。
- **与 span 属性可能不一致**：span 被采样丢掉时计数器仍在。这是想要的（Counter 答总量、
  span 答单轮），但对账时要先说清用哪一个。
