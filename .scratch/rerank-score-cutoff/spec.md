Status: resolved

# 重排分写回并按分剔除

## Problem Statement

重排拿到了 `relevance_score`（0~1，同请求内可比），却只用它排了个序，分数扔了：
`Document.score` 从头到尾装的是融合分。于是不相关的段落照样占 top-k 名额进提示词，
"政策题 + 零命中"那条路径不可达（全文路必然命中，而 `min-similarity` 只管向量路），
`low-score-floor` 判的还是融合分——量纲不对。

## Solution

在重排内部写回分数、按阈值剔除。裁决与代价见 ADR-0060。

| 票 | 事 | 依赖 | 状态 |
| --- | --- | --- | --- |
| 01 | 重排分写回 `Document.score`；`claw4j.rag.rerank.min-score`（默认 0）按分剔；失败不剔 | — | resolved |

## 不做什么

- 不新建独立的剔除类：剔除依赖"这一轮有没有重排分"，那是重排器的内部事实。
- 不让 `min-similarity` 覆盖全文那一路：那是召回层，且全文分的量纲是命中次数。
- 不给 `min-score` 一个非零默认值：跨请求不可比，凭空拍一个数就是在新尺子上乱画刻度。
- 不改 `answer.low-score-floor` 的语义：它继续判注入文档的最高分，只是那个分数现在
  在重排开着时是真的重排分了。
