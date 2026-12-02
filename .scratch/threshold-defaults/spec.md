Status: resolved

# 剩下两个阈值按行业标准取值，越界即失败

## Problem Statement

`rerank.min-score` 补完之后，同一类问题还剩两处：`min-similarity` 与
`answer.low-score-floor` 越界时都被静默夹成默认值（前者配 `1.5` 会变成 `0.5`，方向反了），
而 `low-score-floor` 默认 `null`，ADR-0058 的三档里中间那一档从不触发。

## Solution

越界绑定期抛；两个默认值换成有出处的；两个阈值的关系在启动时校验。
裁决与代价见 ADR-0061。

| 票 | 事 | 依赖 | 状态 |
| --- | --- | --- | --- |
| 01 | `min-similarity` 越界抛、`low-score-floor` 默认 0.6 且越界抛、`low-score-floor > min-score` 交叉校验 | — | resolved |

## 不做什么

- 不合并这两个键：一个决定"给不给"，一个决定"怎么说"，动作不同。
- 不改 `min-similarity` 的作用范围（仍只作用于向量那一路）。
- 不给 `min-similarity` 加"全文那一路的下限"：全文分的量纲是命中次数，与余弦不可比。
