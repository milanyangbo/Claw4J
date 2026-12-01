# 票 01：检索命中分三档，零命中时知识型问题必须说无法核实

**裁决**：ADR-0058（`docs/adr/0058-dependency-failures-visible-to-model.md`）
**Status:** open

## 现状（要改的就是这几行）

- `RagAutoConfiguration:338` 用框架的 `ContextualQueryAugmenter` + `allowEmptyContext(true)`。
  它只判「上下文空不空」，区分不出「这一段确实没写」「相似度低于 `min-similarity` 被挡」。
- `RagAutoConfiguration.DEFAULT_ANSWER_USAGE` 第 5 条：**「资料与问题无关，就忽略它，按你平时的
  方式回答，不要提"资料里没有"」**。这条为闲聊而设，却把政策类问题一起放行了。
- `VectorStoreDocumentRetriever.similarityThreshold(minSimilarity())` 挡掉的结果在注入侧不留痕迹。

## 要做的事

1. 新增命中判定 `KnowledgeHitKind`：`HIT` / `LOW_SCORE` / `NONE`。
   输入是检索回来的 Document 列表（带相似度）与 `min-similarity`、以及一条新的 `low-score-floor`。
2. 写自己的 `QueryAugmenter`（`BiFunction<Query, List<Document>, Query>` 的 `augment`），
   替换框架那个。三档各一套「用法」，拼装仍只在 `promptTemplate` 一处做。
3. 零命中时的用法分两类问题：
   - 知识型（政策、价格、流程、时限、条款）：必须说明这一轮没查到依据、无法核实，建议人工确认；
   - 闲聊：照常回答，不提检索。
4. 三套用法都可配（`claw4j.rag.answer.*`），默认即上面的文本。
5. 零命中与低分各给一个 counter（`claw4j.rag.retrieval.hits`，标签 `outcome`、`engine`）——
   否则"被挡住了多少"永远只能靠日志数。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 有命中且分数够：判 HIT | `KnowledgeHitKindTest#hitWhenTopScoreReachesThreshold` | 类不存在 | ❌ |
| 有命中但最高分低于阈值：判 LOW_SCORE，不是 NONE | `KnowledgeHitKindTest#lowScoreIsNotNone` | 只剩"空/非空"两档时这条红 | ❌ |
| 零命中：判 NONE | `KnowledgeHitKindTest#noneWhenNoDocuments` | 同上 | ❌ |
| 零命中 + 知识型问题：注入的话术要求"无法核实、建议人工确认" | `ExplicitQueryAugmenterTest#knowledgeQuestionWithoutHitsMustSayUnverifiable` | 现在注入的是"按你平时的方式回答，不要提资料里没有"，断言直接红 | ❌ |
| 零命中 + 闲聊：不要求核实，也不提检索 | `ExplicitQueryAugmenterTest#chitchatWithoutHitsIsNotHijacked` | 一刀切改成"必须说无法核实"时这条红（防过度纠正） | ❌ |
| 低分命中：要求对政策与数字说明依据不足 | `ExplicitQueryAugmenterTest#lowScoreAsksForHedgedClaims` | 现在低分与高分注入完全一样 | ❌ |
| 端到端：库里没有这份政策时，回答里出现"无法核实/建议人工"而不是具体天数 | `RagZeroHitTest#missingPolicyIsNotAnsweredFromMemory` | 现在会给出训练记忆里的天数 | ❌ |
| 端到端：问"你好"时知识库为空，回答照常 | `RagZeroHitTest#greetingWithEmptyIndexStillAnswers` | 粗粒度改动后这条红 | ❌ |

## 缺口

- 「知识型 vs 闲聊」的判定放在模板里（让模型自己分），不做前置分类器：分类器要多一次调用，
  且在"库挂了"这种它自己也不确定的时刻最容易错。
- 相似度分数的来源要核：PgVector 的 distance 与 `similarityThreshold` 的口径不同，
  低分档的判据必须以**检索器实际用的那个分数**为准，这条在实现时先用真库测一次再定阈值。
- 框架升级风险：`ContextualQueryAugmenter` 不再用之后，注入路径归本仓维护；
  框架若换掉 `Query`/`Document` 的形状，这里要跟。
