# 票 20：缓存 token 按标准名发两份指标

**Status:** resolved

## 事实

- **先找现成的（2026-11-30 查证）**：GenAI 语义约定已经迁到独立仓库
  `open-telemetry/semantic-conventions-genai`（`docs/gen-ai/gen-ai-token-metrics.md`，仓库状态
  *Development*）。里面明确给出两个 Counter：

  | 指标 | 类型 | 单位 | 说明原文 |
  | --- | --- | --- | --- |
  | `gen_ai.client.inference.usage.cache_read.input_tokens` | Counter | `{token}` | "The number of input tokens served from a provider-managed cache." |
  | `gen_ai.client.inference.usage.cache_write.input_tokens` | Counter | `{token}` | "The number of input tokens written to a provider-managed cache." |

  同一份文档对 `gen_ai.client.inference.usage.input_tokens` 的说明是
  "**including cached tokens**"——所以缓存那部分**不从 input 里减**，两个指标是「总量 + 其中多少」。

- **本仓现状**：命中数在 `claw4j-model` 里已经有了，但走的是自定义名：
  `MeteredChatModel#recordTokens` 发 `claw4j.model.tokens{route,kind=cache-read|cache-write}`。
  `LlmContentObservationHandler`（发标准名的那一层）只发 input / output 两个，缓存那两个没发。
- **取值逻辑在两处**：`usage.getCacheReadInputTokens()`（OpenAI 适配器填）与 DeepSeek 原生
  usage 的 `promptTokensDetails.cachedTokens`（`MeteredChatModel#nativeCachedTokens`）。agent 侧要用，
  就得把这套判断再抄一遍——所以先抽出共用。
- 两个指标都是 **Development 状态**：名字还有可能改。本票只发、不改既有指标，改起来是删两行。

## 做什么

1. `claw4j-model` 新增 `CacheUsage.readInputTokens(Usage)`：先看 `getCacheReadInputTokens()`，
   没有再看 DeepSeek 原生 usage。`MeteredChatModel` 改成调它，判据一处。
2. `LlmContentObservationHandler` 补两个标准 Counter（单位 `{token}`，标签与 input_tokens 一致），
   取不到或为 0 时不发——与现有 token 指标同一条规则：0 会被读成「真的没命中」，与「拿不到」混在一起。
3. **不动** `claw4j.model.tokens`：它带 `route`，回答「哪条路由吃缓存」，标准名带 `gen_ai.*.model`，
   回答「哪个模型」。两者不是替代关系。
4. 不动 input/output 的算法：标准说 input 含缓存，我们现在发的就是完整 prompt tokens，本来就对。

## TDD 用例清单

| 判什么行为 | 用例名 | 先红的样子 | 结果 |
| --- | --- | --- | --- |
| 缓存命中按标准名发出，且 input 不减去命中部分 | `GenAiMetricsTest#cacheTokensUseStandardCounters` | ❌ 现在只有 `claw4j.model.tokens`，标准名一条都没有 | ❌ |
| 没有缓存写入时不发 0（不拿 0 冒充「没命中」） | 同上（同一用例的第二个断言） | ❌ 同上 | ❌ |
| DeepSeek 原生 usage 里的命中数仍能被读到（抽取后行为不变） | `MeteredChatModelTest` 既有那几条 | ✅ 已存在，守住重构 | ✅ |

复核：2026-11-30 `./mvnw -o -pl claw4j-agent -am test -Dtest=GenAiMetricsTest,MeteredChatModelTest`
全绿（16 + 8，0 失败）；`./scripts/verify.sh` 全绿（失败 0 / 错误 0 / 跳过 0）。

反例验过一条：把 `recordTokenCounter` 的守卫从「null 就跳过」改成「null 记 0」，
`cacheTokensUseStandardCounters` 红在「没有写入就不发这条」，报的是 `but was CumulativeCounter`。
另一处变异（守卫全去掉）直接 NPE——那也是红，但不是这条断言在拦，记在这里免得下次误以为验过。

## 缺口

- **成本仍按一档输入价算**：命中部分现在能看见了（两个标准 Counter），但
  `ObservabilityProperties.ModelPrice` 只有 `input` / `output` 两档，`costOf` 也不知道命中数。
  要算准得给缓存命中价——这是配置里的数，不是代码里的常数，等定价。
- **缓存的直方图不发**：语义约定只给 input/output 定义了 `operation.*` 直方图，缓存那两个只有 Counter。

## 裁决

**无需 ADR**：只增两个指标名，不改任何对外契约与行为；删掉这两行即回退。
