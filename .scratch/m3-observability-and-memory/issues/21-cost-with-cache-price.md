# 票 21：成本按缓存命中价分档算

**Status:** resolved

## 事实

- **官方价目（2026-11-30 查证，USD / 1M tokens，高峰档）**：

  | 模型 | 缓存命中 | 缓存未命中 | 输出 |
  | --- | --- | --- | --- |
  | `deepseek-flash`（V4.1-Flash） | 0.006 | 0.30 | 1.20 |
  | `deepseek-v4-pro`（V4-Pro-0813） | 0.044 | 1.32 | 3.96 |

  错峰正好是上表的一半：`0.003 / 0.15 / 0.60`、`0.022 / 0.66 / 1.98`。
  高峰时间是 UTC 周一至周五 `01:00–04:00`、`06:00–10:00`（北京时间 `09:00–12:00`、
  `14:00–18:00`，周末与中国法定假日整天算错峰）。
- **本仓 `application.yml` 里的 `input` / `output` 正是高峰档**（0.30 / 1.20、1.32 / 3.96），
  `ObservabilityConfigBindingTest` 的注释也写着「峰时价」。所以缺的只有命中档，不是把整张表换掉。
- **量级**：命中价是未命中的 1/50（flash）与 1/30（pro）。稳定前缀（系统提示、知识库原文、
  工具描述）命中率通常 80% 以上——不按命中算，输入成本会被高估近一倍以上。
- **命中数已经有了**：`CacheUsage.readInputTokens(Usage)`（票 20），标准里 `input_tokens`
  是 "including cached tokens"，所以「未命中 = 输入 − 命中」。
- **一个对不上的地方（不进本票）**：有来源称 `deepseek-v4-pro` 自 2026-09-14 起路由到 V4.1-Flash
  并按 Flash 计费，另一来源仍列 V4-Pro 单价。两者矛盾，只能看账单确认，不改配置。

## 做什么

1. `ModelPrice` 加第三档 `cacheRead`；**没配时按输入价算**（与今天完全一样，不引新的「未知」语义——
   模型整体没配价仍然是「不知道」，不写 0）。
2. `costOf(model, inputTokens, cachedInputTokens, outputTokens)`：命中部分按命中价、其余按未命中价。
   `cached` 先夹到 `[0, input]`，防厂商报来脏数把成本算成负数。
3. `application.yml` 给两个模型补 `cache-read`（高峰档：0.006 / 0.044），与既有两档同一时段的价。
4. handler 把 `CacheUsage.readInputTokens(usage)` 传给 `costOf`。

## TDD 用例清单

| 判什么行为 | 用例名 | 先红的样子 | 结果 |
| --- | --- | --- | --- |
| 命中部分按命中价算，未命中部分按输入价算 | `GenAiMetricsTest#costCountsCacheHitsAtCachePrice` | ❌ 现在全按输入价，80/100 命中时算出来是 4 倍 | ❌ |
| 没配命中价时仍按输入价（与今天一致，不是「不知道」） | `GenAiMetricsTest#costFallsBackToInputPriceWhenCachePriceMissing` | ❌ 现在这个字段还不存在 | ❌ |
| 命中数大于输入数时不出现负成本 | 同上（第二个断言） | ❌ | ❌ |
| yml 里两个模型的命中价能绑进来 | `ObservabilityConfigBindingTest#pricingBindsFromApplicationYml` | ❌ yml 里没有 `cache-read` | ❌ |

复核：2026-11-30 `./mvnw -o -pl claw4j-agent -am test -Dtest=GenAiMetricsTest` 全绿（18 条），
`-pl claw4j-app -am test -Dtest=ObservabilityConfigBindingTest` 全绿（3 条），
`./scripts/verify.sh` 全绿（失败 0 / 错误 0 / 跳过 0）。

反例验过一条：把 `cacheReadPrice` 写死成 `price.input()`（即不分档），`costCountsCacheHitsAtCachePrice`
红在期望 `3.048E-5` 实得 `5.4E-5`——**同一轮问答，不分档会高估 77%**，这就是这条票的全部理由。

## 缺口

- **峰谷不分**：`gen_ai.usage.cost` 按高峰价算，错峰时段（晚上、周末、假日）实际是一半，
  所以这个数是**上界**。要精确到时段得给 `costOf` 传时刻，并把高峰窗口与节假日表变成配置——
  节假日是每年变的外部日历，本票不做。判断依据写在 yml 注释里。
- **`deepseek-v4-pro` 的计费口径待对账**（见事实最后一条）。
- **本仓只有 `gen_ai.usage.cost` 这一个「非标准」属性**：OTel 没有 cost，这是 Langfuse 的映射。
  标准名那条路（缓存 token 用量）已由票 20 补上，两边可以互相校验。

## 裁决

**无需 ADR**：只给既有价目表加一档、给一个方法加一个入参，配价是部署数据不是架构决策；
删掉 `cache-read` 就回到今天的行为。
