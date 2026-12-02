# ADR-0065：GenAI 指标的桶只按 SLO 边界发，拿不到的 token 不发

**日期**：2026-12-02
**状态**：accepted

## 背景

L 节 review 时实测到两处与 OTel GenAI 约定对不上的地方，性质不同：一处是配置把桶撑坏了，
一处是上游把字段丢了。

**其一：一条时长指标发了 285 个桶。** 实测 `/actuator/prometheus` 里
`gen_ai_client_inference_duration_s_bucket` 有 **285** 条序列，两条 token 分布各 **276** 条；
而仓里真实延迟是 0.8–40 秒，token 是几百到几千。有效区间里只有零星几个桶有非零计数。

成因不是"没配桶"——代码里早就有 SLO 边界（`DURATION_BUCKETS` 0.01…60、
`TOKEN_BUCKETS` 1…67108864）。触发点是 `application.yml` 的 `percentiles-histogram: true`：
Micrometer 的 `DistributionStatisticConfig.getHistogramBuckets` 里那两段是**两个独立的 `if`**，
自动生成的百分位桶集合先放进去，再把每个 SLO 边界 `add` 进同一个 `TreeSet`——两者是并集，
不是二选一。实测把这一段去掉之后，同一条指标从 285 条降到 13 条、token 两条从 276 条降到 15 条
（`0.01…60` 与 `1…67108864` 加 `+Inf`），`le="2.5"` 那条第一次有了非零计数。

一处**没能定死**的地方，记下来免得后人重新推一遍：单测里手搓一个
`DistributionSummary.builder(...).publishPercentileHistogram()` 只有 **0** 个桶，只给 SLO 是 12 个，
两者相加也不到 30——也就是说生成那套桶的还有一层不在 builder 上（`SimpleMeterRegistry` 走不到），
所以单测锁的是"有没有要求自动桶"这个输入，后果由实机抓取证明。

后果有两层：`histogram_quantile` 只落在一两个桶里，p95/p99 算出来没有意义；每个标签组合
285 条时间序列压给 Prometheus。

**其二：标准第 7 个 token 指标发不出来。** OTel GenAI 约定有 7 个 token instrument，
我们发了 6 个，缺 `gen_ai.client.inference.usage.reasoning.output_tokens`。

DeepSeek 的响应里**有**这个数（实测一次调用：`completion_tokens=29`，
`completion_tokens_details.reasoning_tokens=27`）。但 Spring AI 2.0.2 把它在反序列化那一步
就丢了：`org.springframework.ai.deepseek.api.DeepSeekApi$Usage` 这个 record 只有
`completionTokens` / `promptTokens` / `totalTokens` / `promptTokensDetails` 四个字段
（`javap` 可验，仓库里没有 `CompletionTokensDetails` 这个内部类）；`Usage` 接口也只有
`getPromptTokens` / `getCompletionTokens` / `getTotalTokens` / `getCacheReadInputTokens` /
`getCacheWriteInputTokens`。`getNativeUsage()` 返回的就是那个 record，同样没有。

## 可选方案

**桶这一层：**

| 方案 | 结果 | 问题 |
| --- | --- | --- |
| A. 保留 `percentiles-histogram`，给每个指标补 `minimum/maximum-expected-value` | 仍是两套并集，只是自动集被压窄 | 同一件事配两遍；四个指标要在 yml 里各写一组上下界，改代码里的 SLO 时不会同步 |
| B. 去掉 `percentiles-histogram`，只留代码里的 SLO 边界 | 桶数 = SLO 条数 + 1（时长 13、token 15） | 分辨率降到 12/14 档 |
| C. 去掉 SLO，只留自动桶 | 桶数不变（还是到 4.2e18） | 保留的正是那套没有语义的边界 |

**token 这一层**：补一个数就能凑满 7 个，但标准原话是拿不到就**不要猜**。

## 裁决

1. **选 B，桶只由 SLO 边界决定。** 理由不是"少一点更好看"：SLO 边界当初就是按标准量级挑的，
   自动集等于把同一件事再配一遍，而且它的上界是 `+Infinity`，那条桶永远不会有计数。
   删掉 `percentiles-histogram` 不影响 `_bucket` 的存在——Micrometer 的
   `isPublishingHistogram()` 只要 SLO 非空就为真，`histogram_quantile` 照常可用。
2. **`percentiles: 0.5,0.95,0.99` 一并删。** 实测 Prometheus 抓取里**没有任何** `quantile`
   序列：客户端分位数这个 registry 根本不读。留着只会让人以为 p95 有地方可查。
3. **reasoning tokens 不发。** 上游没有这个字段就编不出来，发一个假的比少一个更坏：
   成本口径里"思考花的那部分"会凭空多出一块。等 `spring-ai-deepseek` 的
   `DeepSeekApi$Usage` 补上 `completionTokensDetails`——回来时改
   `LlmContentObservationHandler#recordTokens` 那一处，与 `cache_read` 同形（Counter 一档，
   没有 operation 直方图，标准对这两个只有 Counter）。

## 代价

- 时长分位数分辨率降到 12 档（0.01 / 0.025 / 0.05 / 0.1 / 0.25 / 0.5 / 1 / 2.5 / 5 / 10 / 30 / 60）。
  0.01 以下与 60 以上合并进两端桶。仓里实测延迟落在 0.8–40 秒，够用。
- token 分布降到 14 档（1 … 67108864），同样按标准给的量级。
- **少了 reasoning tokens 这一档**：输出 token 总数仍包含它（DeepSeek 的 `completion_tokens`
  已经含 reasoning），所以"花了多少"是准的，缺的是"其中多少花在思考上"。

## 退场条件

- 出现需要秒级以下分辨率的场景（例如要看 10ms 级首字）→ **加 SLO 边界**，而不是把自动桶开回来。
- `spring-ai-deepseek` 补了 `completionTokensDetails` → 按裁决第 3 条那一处加一行，撤销"不发"。
- 换掉 Prometheus registry（例如改走 OTLP metrics）→ 客户端分位数才有意义，`percentiles` 那三条
  要重新评估。
