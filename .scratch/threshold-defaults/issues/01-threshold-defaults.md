# 01: 两个阈值按行业标准取值，越界与死配置都在启动时暴露

**What to build:** `min-similarity` 越界绑定期抛（0 表示这一路不筛）；`low-score-floor`
默认 `0.6`、越界抛、配 `0` 显式关闭；两者关系（`low-score-floor > min-score`）在启动时校验。

**裁决：** [ADR-0061](../../../docs/adr/0061-threshold-defaults-and-validation.md)

**Blocked by:** —

**Status:** resolved

## 做什么

- `RagProperties` 顶层构造：`min-similarity` 落在 `[0,1]` 之外抛（原来是静默回落默认值）。
- `Answer`：`DEFAULT_LOW_SCORE_FLOOR = 0.6`；`[0,1]` 之外抛（原来 `>1` 夹成 `1.0`）；
  配 `0` 转成 `null`（判档那边只认 null，不多一条"0 也算关"的判据）。
- 顶层交叉校验：`rerank.enabled() && minScore > 0 && lowScoreFloor != null && lowScoreFloor <= minScore`
  → 启动失败。这是"两个键各自都对、组合起来是死的"。
- **删掉 `Answer` 的两参构造器**：record 有两个构造器时，Spring Boot 的取值对象绑定选不定用哪个，
  `claw4j.rag.answer.low-score-floor` 会被整体忽略——测试先红了才发现的（见下）。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| `min-similarity` 越界启动失败 | `RagPropertiesTest#rejectsOutOfRangeMinSimilarity` | 静默夹成 `0.5`：配 `1.5`（本意全挡）变成几乎不挡，方向反了 | ✅ |
| 配 0 是"这一路不筛"，与没配不同 | `RagPropertiesTest#zeroMinSimilarityDisablesTheFilter` | 把 0 也当"没配"，两个状态混成一个 | ✅ |
| `low-score-floor` 默认 0.6 | `RagPropertiesTest#lowScoreFloorDefaultsOn` | 默认 null = ADR-0058 的三档只实现了两档 | ✅ |
| `low-score-floor` 越界启动失败 | `RagPropertiesTest#rejectsOutOfRangeLowScoreFloor` | `>1` 夹成 `1.0`：把这个错误藏起来 | ✅ |
| 配 0 显式关掉那一档 | `RagPropertiesTest#zeroDisablesLowScoreFloor` | 0 被当成阈值本身，判档逻辑要两处判断 | ✅ |
| 两个阈值的关系不成立时启动失败 | `RagPropertiesTest#rejectsLowScoreFloorNotAboveMinScore` | 组合死了：低分档永远不触发，而两个键各自都对 | ✅ |
| 重排关掉时不校验关系 | `RagPropertiesTest#skipsCrossCheckWhenRerankDisabled` | 误伤：那时判的不是同一个分 | ✅ |

## 反例

- 把交叉校验短路成 `false && ...` → `rejectsLowScoreFloorNotAboveMinScore` 红。
- **真实踩到的一条**：加了 `Answer(Boolean, String)` 两参构造之后，`low-score-floor` 的两个用例
  同时红（绑定得到 `0.6`，即键被忽略）。这证明这条测试不是形式化的——它抓到了一个
  "配置写了、值没进来、启动不报错"的静默失效，而那正是本次要消的形态。

## 缺口与已知边界

- **`min-similarity` 仍只作用于向量那一路**：全文那一路的分是命中次数，与余弦不可比。
- **交叉校验会拒绝一种本来能跑的配置**：`min-score: 0.7` + 默认 `low-score-floor: 0.6` 启动失败。
  这是有意的——那套配置下低分档是死的。
- **默认启用低分档会改回答措辞**：最高分落在 `[0.5, 0.6)` 的那些轮会带"依据不足"。

## 复核

复核：2026-12-02 `./scripts/verify.sh` —— 13 个模块 BUILD SUCCESS，失败 0 / 错误 0 / 跳过 0；
`claw4j-rag` 130 条用例（`RagPropertiesTest` 6 → 13）。
