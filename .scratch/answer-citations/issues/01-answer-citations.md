# 01: 回答带出处编号，缺了由系统补

**What to build:** 提示词把「标出处」从建议改成硬性要求（有命中与低分两档都要求）；出站前由
`CitationGuardAdvisor` 确定性校验回答里的 `[n]`，与这一轮注入的段落数比对，不合规就追加一份
本轮资料清单，并记 `claw4j.rag.citation{result}`。

**裁决：** [ADR-0062](../../../docs/adr/0062-answer-citations.md)

**Blocked by:** —

**Status:** resolved

## 做什么

- `Citation`（`io.github.claw4j.rag.citation`）：解析回答里的 `[n]`，给出三档判定
  `OK` / `MISSING` / `OUT_OF_RANGE`；`sources(...)` 拼兜底清单（最多 5 条，多的写「…等 N 段」）。
- `CitationGuardAdvisor`（同包，`CallAdvisor` + `StreamAdvisor`）：
  - order = RAG advisor 的 order − 1：在检索外层（看得到最终回答）、脱敏内层（补的清单也会被打码）；
  - 注入段落从 `RetrievalAugmentationAdvisor.DOCUMENT_CONTEXT` 取，**取不到或为空就不判**；
  - 不合规 → 追加清单 + WARN 一行（引用列表与注入条数，不带正文）；
  - 流式：逐块透传，收尾时若不合规则在末尾多发一个带清单的 chunk（与脱敏收尾同一手法）。
- 提示词：`DEFAULT_ANSWER_USAGE` 第 1 条改成硬性要求（「必须标」「整段至少一处」）；
  `LOW_SCORE_USAGE` 加一条——低分档可以引用，但引用时必须标编号。
- `RagAutoConfiguration` 注册该 advisor；不改任何配置键（ADR 里记了为什么不加开关）。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 提示词把出处写成硬性要求 | `AnswerUsageTest#defaultRequiresCitation` | 第 1 条是条件式「就据此回答并标出处」，模型可以整段不标 | ✅ |
| 低分档也要求标编号 | `AnswerUsageTest#lowScoreTierAlsoRequiresCitation` | 低分档只写「可以引用」，编号一个字没提 | ✅ |
| 合规就原样返回 | `CitationGuardTest#keepsCompliantAnswer` | 现在没有这个 advisor，回答出站前无人看 | ✅ |
| 一个编号都没有 → 补清单 | `CitationGuardTest#appendsSourcesWhenModelForgot` | 漏了出处，用户回不到原文，而系统一声不响 | ✅ |
| 编号越界 → 也算不合规 | `CitationGuardTest#outOfRangeCountsAsMissing` | 只注入 2 段却引了 `[7]`，比不标更坏：指向不存在的原文 | ✅ |
| 注入 0 段 → 不判、不补 | `CitationGuardTest#noDocumentsNothingToCheck` | 零命中那档被要求「标出处」，而它没有可引的东西 | ✅ |
| 清单超过 5 条要截断 | `CitationGuardTest#capsLongSourceList` | 8 段全列会淹掉回答 | ✅ |
| 流式末尾多一个 chunk | `CitationGuardTest#streamGetsFooterAsExtraChunk` | 流式路径上不补，于是两条出口行为不一致 | ✅ |
| 判定结果进指标 | `CitationGuardTest#recordsVerdictMetric` | 合规率没有出口，提示词改了有没有用只能人肉读回答 | ✅ |

## 反例（证明测试不是空跑）

- 把 `verdict()` 恒返回 `OK` → `appendsSourcesWhenModelForgot`、`outOfRangeCountsAsMissing` 红。
- 把越界判成 `OK`（只判"有没有编号"）→ `outOfRangeCountsAsMissing` 红。
- 流式收尾去掉 `concatWith` → `streamGetsFooterAsExtraChunk` 红。

## 缺口与已知边界

- **清单不证明因果**：它说的是"这一轮检索到这些"，不是"这一句出自这里"。逐句对应只能靠模型自己标。
- **编号可能是巧合**：回答里本来就有 `[1]`（比如自带的列表标记）时会被判成合规。误判方向是"少补一次
  清单"，不会误导用户去点一个不存在的东西——越界那条拦得住。
- **语义缓存命中**：缓存里存的是旧回答，若旧回答没标出处，出站时照样会补清单。
- **"资料无关"与"忘了标"从外面分不开**：检索到了段落、但模型判断无关而按第 5 条照常作答时，
  回答里不会有编号，校验会把它记成 `missing` 并补一份清单。清单本身无害（它只说"这一轮检索到
  这些"），但 `missing` 会因此偏高——所以那个指标读的是趋势，不是"模型违约率"。

## 复核

复核：2026-12-02 `./scripts/verify.sh` —— 13 个模块 BUILD SUCCESS，失败 0 / 错误 0 / 跳过 0，
全仓 1238 条用例；`claw4j-rag` 15 个测试文件、行覆盖率 91.1%。实机：见
`docs/acceptance/2026-12-02/e5-c-cited.json`（加出处之后重跑第三问）。
