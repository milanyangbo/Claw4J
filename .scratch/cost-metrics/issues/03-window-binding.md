# 03: 错峰窗口按模型绑定，嵌入价这才敢填

**What to build:** `PricingWindow` 加 `models`（空 = 全部模型），`factorAt` 按模型过滤；
价格表填 `text-embedding-v4`。

**裁决：** [ADR-0071](../../../docs/adr/0071-cost-and-embedding-meters.md) 裁决二的补丁

**Blocked by:** [01](01-cost-counter.md)（缺价不写那条要与它一致）

**Status:** resolved

## 背景

票 01 里没给嵌入配价，理由写的是"配了会算错"：`pricing-windows` 是全局的，`factorAt` 只看时刻、
不看模型，夜里那条通义 embedding 会被按 DeepSeek 的错峰价减半。当时把这个补丁留成了缺口。

现在补上。没有这一步，嵌入的成本要么空着、要么是错的数。

## 做什么

1. **`PricingWindow` 加 `models`**：`List<String>`，空表示"对所有模型生效"——这样现有配置
   一个字不改、行为与加字段之前完全一致。
2. **`covers` 拆成两问**：`covers(Instant)`（时段是否覆盖）与模型名单分开判，合成
   `covers(model, at)`。`factorAt` 改成收模型名。顺序语义不变：仍按配置顺序取第一个命中的窗口，
   只是先按模型筛一遍。
3. **拼错就启动失败**：`ObservabilityProperties` 紧凑构造器里校验窗口声明的每个模型都在 `pricing` 里。
   拼错一个名字不会报错、只会让那一档永远不匹配——症状是"账单一倍"，而没人会想到配置。
   消息点名窗口 `label`、拼错的模型名，以及价格表里现有的模型（排序后打印，同一条错配每次同一句话）。
4. **填嵌入价**：`application.yml` 加 `text-embedding-v4: input 0.07 / cache-read 0.07 / output 0`，
   注释写清出处（阿里云百炼价格页 `$0.07`/百万输入 token）。`off-peak` 窗口的 `models` 只列两个
   DeepSeek 模型——通义 embedding 没有错峰价，这是这个补丁存在的全部理由。

## TDD 用例清单

新起 `PricingWindowTest` 而不是塞进 `GenAiMetricsTest`：后者已经有 26 条方法，顶到上限
（`MAX_METHODS=26`）。而且这两件事本来就该分开测——一个测"指标名对不对"，一个测"窗口匹配对不对"。

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 绑了名单的窗口只对名单里的打折；嵌入按标价 | `PricingWindowTest#windowOnlyAppliesToListedModels` | `factorAt` 没有模型参数，嵌入也被减半 | ✅ |
| 不写 `models` 时对全部模型生效（向后兼容） | `PricingWindowTest#windowWithoutModelsAppliesToEverything` | 同上 | ✅ |
| 模型名拼错在构造期就抛，消息带窗口名与模型名 | `PricingWindowTest#unknownModelInWindowFailsAtStartup` | 静默不匹配 | ✅ |

复核：2026-12-03 `./mvnw -o -pl claw4j-observability -am -Dtest=PricingWindowTest test`（3/3 绿）与
`-Dtest=GenAiMetricsTest`（26/26 绿，改了三参构造后老用例仍绿）。
yml 那一半（`pricing-windows[].models` 与新增的 `text-embedding-v4`）只做到"能绑上"由
`ApplicationAssemblyTest` 那类加载 yml 的用例间接保证；**没有在错峰时段起实例看账**——那需要
等一个工作日的 UTC 00:00–01:00，属于端到端验收，见 README-testing-capabilities 的 L13。

## 缺口

- **时段窗口的优先级仍只由配置顺序决定**：两个窗口都覆盖同一模型同一时刻时，前者赢，没有"更具体优先"
  这种规则。写反了不报错，只会在那一小时的账上体现。要更聪明的匹配得先有需求。
- **节假日仍未建模**：中国法定假日 DeepSeek 也算错峰，这里是按工作日算的（代价：假日按高峰价，
  偏高一倍）。这条从票 22 留着，没变。
- **`cache-read` 填成与 `input` 同价**：通义 embedding 没有缓存这一档，写同一个值是"明确没有折扣"
  而不是"我忘了配"——`costOf` 的缺省回落也是这个语义。
