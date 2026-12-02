# 02: 两路召回各一条 span

**What to build:** `HybridDocumentRetriever` 给向量那一路与全文那一路各起一条 observation：
`claw4j.rag.lane.vector` / `claw4j.rag.lane.keyword`，带 `hits`、`top_score`、失败与否。

**裁决：** [ADR-0063](../../../docs/adr/0063-retrieval-observability.md)

**Blocked by:** —

**Status:** resolved

## 做什么

- `HybridDocumentRetriever` 增加 `ObservationRegistry`（保留原三参构造器，指向 `NOOP`）。
- 每一路：`attempt(...)` 里包一层 observation，结束时写
  `claw4j.rag.lane`（`vector` / `keyword`）、`hits`（这一路返回条数）、
  `top_score`（这一路的首条分数，没有分数时写 `n/a`）、`failed`（true/false）。
- 一路失败：span 照样产出，标 `failed=true`，并记 `error.type`。**不吞**：外层仍按原逻辑
  两路都挂才抛。
- `hybrid.enabled=false`（没有全文那一路）时只有向量那一条，不建一条空的全文 span。
- 注入 `NOOP` 注册表时行为与今天完全一样（不多一层 try/catch，也不改返回值）。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 两路各一条 span，名字与 hits 对得上 | `HybridLaneObservationTest#eachLaneGetsItsOwnSpan` | 现在一条都没有，只有外层 `claw4j.rag.retrieve` | ✅ |
| 一路失败仍然产出这条 span 且标 failed | `HybridLaneObservationTest#failedLaneIsMarkedNotDropped` | 失败只留一行 WARN，trace 上这一路是空白 | ✅ |
| 没有全文那一路时只有向量一条 | `HybridLaneObservationTest#singleLaneDeploymentHasOneSpan` | 会多出一条 `hits=0` 的全文 span，看起来像"全文没召回到" | ✅ |
| NOOP 注册表下结果不变 | `HybridLaneObservationTest#noopRegistryKeepsFusedResults` | 加了观测之后融合顺序或条数变了 | ✅ |
| 两路都挂仍然抛（观测不改变失败语义） | `HybridLaneObservationTest#bothLanesFailingStillThrows` | 包了 try/catch 之后异常被吞，这一轮按"零命中"回答 | ✅ |

复核：2026-12-02 `./scripts/verify.sh` 全绿。
