# 票 01：检索命中分三档，零命中时知识型问题必须说无法核实

**裁决**：ADR-0058（`docs/adr/0058-dependency-failures-visible-to-model.md`）
**Status:** resolved

## 现状（要改的就是这几行）

- `RagAutoConfiguration` 原来用框架的 `ContextualQueryAugmenter` + `allowEmptyContext(true)`。
  它只判「上下文空不空」，区分不出「这一段确实没写」「相似度低于 `min-similarity` 被挡」。
- `RagAutoConfiguration.DEFAULT_ANSWER_USAGE` 第 5 条：**「资料与问题无关，就忽略它，按你平时的
  方式回答，不要提"资料里没有"」**。这条为闲聊而设，却把政策类问题一起放行了。
- `VectorStoreDocumentRetriever.similarityThreshold(minSimilarity())` 挡掉的结果在注入侧不留痕迹。

## 做完的样子

1. `KnowledgeHitKind`（`rag/retrieval`）：`HIT` / `LOW_SCORE` / `NONE`。取**最高分**判档，
   拿不到分数时按 HIT（"没给分"不是"分很低"）。低分线配了才判——融合分与重排分量纲不同，
   给一个通用阈值等于在不知道刻度的尺子上画刻度。
2. `ExplicitQueryAugmenter`（`rag` 根包）：实现框架的 `QueryAugmenter`，`mutate()` 只换 text，
   history 与 context（装着身份）原样带过去。三档三套「用法」，拼装仍只在 `RagAutoConfiguration.wrap`
   一处做。
3. 零命中那套分两类问题：闲聊照常且不许提检索；政策/价格/流程/时限/条款/资质必须说「无法核实」
   并建议人工确认，且禁止用记忆里的旧数字作答。
4. `RagProperties.Answer` 加 `low-score-floor`（默认空 = 不判低分档），yml 里带注释。
5. 指标：`claw4j.rag.injected` / `empty_recall` / `top_score` 与 span 上的 `scores` 本来就有，
   这一票没再加新指标——重复记一份只会让"哪个数是真的"多一个候选。

## TDD 用例清单

| 判什么 | 用例 | 状态 |
| --- | --- | --- |
| 一段都没有 → NONE | `KnowledgeHitKindTest#noneWhenNoDocuments` | ✅ |
| 没配低分线：有命中一律 HIT | `KnowledgeHitKindTest#hitWhenNoFloorConfigured` | ✅ |
| 最高分过线 HIT、差一点 LOW_SCORE（不是 NONE） | `KnowledgeHitKindTest#lowScoreIsNotNone` | ✅ |
| 取最高分而不是第一条 | `KnowledgeHitKindTest#topScoreWins` | ✅ |
| 一条分数都没有时按 HIT，不读成零分 | `KnowledgeHitKindTest#missingScoresAreNotZero` | ✅ |
| 有命中：资料照常注入，还是原来那套用法 | `ExplicitQueryAugmenterTest#hitsKeepTheExistingUsage` | ✅ |
| 零命中：写明没查到，并要求对政策类问题说无法核实 | `ExplicitQueryAugmenterTest#noHitsAsksForUnverifiableInsteadOfGuessing` | ✅ |
| 零命中但问的是闲聊：不要求核实，也不许提检索 | `ExplicitQueryAugmenterTest#noHitsDoesNotHijackChitchat` | ✅ |
| 低分命中：还能引用，但政策与数字要说依据不足 | `ExplicitQueryAugmenterTest#lowScoreAsksForHedgedClaims` | ✅ |
| 没配低分线：0.52 也算命中 | `ExplicitQueryAugmenterTest#withoutFloorEverythingCountsAsHit` | ✅ |
| 改写只动 text：历史与上下文原样带过去 | `ExplicitQueryAugmenterTest#historyAndContextArePreserved` | ✅ |
| 端到端：库里没有这份政策时，回答出现"无法核实" | — | ⏳ |
| 端到端：知识库为空时问"你好"，回答照常 | — | ⏳ |

两条端到端没写：它们要真模型按指令行动，单测保证不了模型的行为，只能保证"它收到的输入里有那句
指令"（上表第 6–9 条已经钉住这件事）。要验行为得用真实 key 跑一轮对照，那是验收动作，不进回归。

## 缺口

- **三套用法是常量，不是配置项**（与原计划的偏差）：原想开 `no-hit-instructions` /
  `low-score-instructions` 两个键，但那样要多两个配置键加一份花括号校验，而行为还没在真实
  问题分布上验过。等行为定了再开，避免"先开一堆键、每套都要维护"。
- 「知识型 vs 闲聊」由模型自己分（一条模板里写两句），不做前置分类器：分类器要多一次调用，
  且在"库挂了"这种它自己也不确定的时刻最容易错。
- `min-similarity` 默认值没动：先让"被挡住"可见，再谈调参。

## 复核

复核：2026-12-01 `./scripts/verify.sh` —— 13 个模块 BUILD SUCCESS，失败 0 / 错误 0 / 跳过 0；
`claw4j-rag` 13 个测试文件、单文件最多 26 个方法、行覆盖率 88.4%（上一版 87.6%）。
