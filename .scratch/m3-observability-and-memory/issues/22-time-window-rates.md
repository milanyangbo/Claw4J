# 票 22：成本按请求完成时刻查时段费率

**Status:** resolved

## 事实

- **DeepSeek 峰谷**（2026-11-30 查证）：高峰 UTC 周一至周五 `01:00–04:00`、`06:00–10:00`；
  其余 + 周末 + 中国法定假日一律半价。`pricing` 里现在填的三档都是高峰价，所以**夜间与周末
  成本被算高一倍**；白天正好高峰，上班时间看不出来。
- **行业形状**（见 ADR-0047）：Langfuse 的定价层级只按 token 长度，不支持时段；GoModel 用
  `time_windows` + 基础价，按**请求完成时刻**、一律 UTC、左闭右开。
- **已有依赖**：`costOf` 已经把命中部分单拎出来（票 21），这里只是再乘一个时段因子。

## 做什么

1. 配置加 `claw4j.observability.pricing-windows`：每项 `label` / `factor` / `utc[]`，
   区间含 `days`（全名 `MONDAY`…`SUNDAY`，空=每天）、`from`、`to`（省略=当天结束）。默认空 = 不分时段。
2. `costOf(model, input, cachedInput, output, at)` 多一个时刻入参：命中窗口则整体乘因子，
   没命中按 1.0。时刻由调用方给（`onStop` 里取 `Instant.now()`），方法内部不读时钟——
   否则时段逻辑只能靠「等真的到晚上」来测。
3. 区间校验在构造期：`to` 早于 `from` 直接报错。跨午夜请拆两段，不做隐式推断。

## TDD 用例清单

| 判什么行为 | 用例名 | 先红的样子 | 结果 |
| --- | --- | --- | --- |
| 高峰时刻按标价算 | `GenAiMetricsTest#costFollowsTimeWindowRate` | ❌ 现在没有时段概念，永远按标价——这条暂时是绿的，改成「错峰」那条后就红 | ❌ |
| 错峰时刻整体减半（含命中档） | 同上 | ❌ 现在错峰也按全价，算出两倍 | ❌ |
| 区间左闭右开：正好 `01:00` 属于高峰 | 同上 | ❌ | ❌ |
| 周末整天算错峰 | 同上 | ❌ | ❌ |
| `to` 早于 `from` 的窗口在构造期被拒 | 同上（第二个用例） | ❌ | ❌ |
| yml 里的窗口能绑进来（两个模型的错峰价生效） | `ObservabilityConfigBindingTest#pricingBindsFromApplicationYml` | ❌ yml 里没有 `pricing-windows` | ❌ |

复核：2026-11-30 `./mvnw -o -pl claw4j-agent -am test -Dtest=GenAiMetricsTest` 全绿（20 条），
`-pl claw4j-app -am test -Dtest=ObservabilityConfigBindingTest,TraceExportTest` 全绿（3 + 7），
`./scripts/verify.sh` 全绿（失败 0 / 错误 0 / 跳过 0）。

反例验过一条：把 `factorAt` 改成恒返 1.0（即不分时段），`costFollowsTimeWindowRate` 红在
「周一 00:30 错峰」那条断言。

**踩到一个绑定坑**：`days: [MON, TUE]` 绑不进 `DayOfWeek`——Spring 绑枚举按 **enum 常量名精确匹配**，
`MON` 会在启动期直接报 `Failed to bind ... to java.time.DayOfWeek`。配置里改成 `MONDAY…SUNDAY`，
注释写明原因；没有为此加全局转换器（一个配置点的便利不值得改整个应用的枚举绑定行为）。

## 缺口

- **法定节假日不建模**：节假日按高峰价算，偏高一倍。要准得引一份中国法定节假日日历，
  属配置数据来源问题，不在本票。
- **`deepseek-v4-pro` 的计费口径仍待对账**：有来源称它已路由到 Flash 并按 Flash 计费，
  另一来源仍列 Pro 单价。价目表按官方 rate card 保留 Pro 一行。

## 裁决

**ADR-0047**：时段费率按 time-window rate card 处理，基础价为高峰价，按请求完成时刻、UTC、
左闭右开。退场条件见该 ADR。
