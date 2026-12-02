Status: resolved

# 指标桶只按 SLO 边界发

## Problem Statement

L 节 review 时量到：`gen_ai.client.inference.duration` 在 `/actuator/prometheus` 里发布了
**285** 个桶，两条 token 分布各 **276** 个，而真实延迟是 0.8–40 秒、token 是几百到几千。

成因不是"没配桶"——代码里 SLO 边界早就有（时长 0.01…60、token 1…67108864）。触发点是
`application.yml` 的 `percentiles-histogram: true`：Micrometer 的
`DistributionStatisticConfig.getHistogramBuckets` 里那两段是两个独立的 `if`，自动生成的百分位桶
与 SLO 边界进同一个 `TreeSet`，是并集不是二选一。去掉它之后同一条指标 285 → 13 条。
实测 `duration` 285 个桶里 252 个大于 60 秒。

后果：`histogram_quantile` 落在一两个桶里，p95/p99 没有意义；每个标签组合 285 条序列。

另有一条配置是死的：`percentiles: 0.5,0.95,0.99`。实测抓取里**没有任何** `quantile` 序列——
Prometheus registry 不读客户端分位数，留着只让人以为 p95 有地方可查。

## Solution

裁决与代价见 ADR-0065：**桶只由代码里的 SLO 边界决定**，自动桶不开；客户端分位数一并删。
删掉 `percentiles-histogram` 不会让 `_bucket` 消失——`isPublishingHistogram()` 只要 SLO 非空
就为真，`histogram_quantile` 照常可用。

| 票 | 事 | 依赖 | 状态 |
| --- | --- | --- | --- |
| 01 | 删 4 条 `percentiles-histogram` 与 2 条 `percentiles`；加配置契约测试；README 的 L13 按实测改桶那一段，并补 reasoning tokens 的现状 | — | resolved |

## 不做什么

- **不改代码里的 SLO 边界**：那 12 / 14 档是按标准量级挑的，仓里实测延迟落在中间，够用。
- **不给 `minimum/maximum-expected-value`**：那是方案 A，等于同一件事配两遍，且改 SLO 时两处不同步。
- **不发 reasoning tokens**：标准第 7 个 token 指标，DeepSeek 确实返回（实测 27/29），但
  Spring AI 2.0.2 的 `DeepSeekApi$Usage` 没有 `completionTokensDetails` 字段，反序列化那一步就丢了，
  `getNativeUsage()` 也拿不到。编一个数比少一个更坏（ADR-0065 裁决 3）。
- **不改 `baseUnit("{token}")`**：Prometheus 会把它拼成 `…_input_tokens__token__total`，名字不好看，
  但 OTLP 才是主出口，那里 `{token}` 是标准单位；为抓取端点好看去改单位，等于让主出口不合标准。
