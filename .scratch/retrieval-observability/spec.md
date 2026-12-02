Status: resolved

# 检索的观测与回答的可回放

## Problem Statement

模型、Embedding、工具三层有 span，检索这一层没有：

- `PgVectorStore` 建的时候没传 `observationRegistry`，默认 `NOOP`，向量检索一条 span 都没有；
- 检索 span 只有条数与分数，没有"命中了哪几篇"，无法回答"排第一的是旧版制度还是当前合同"；
- 混合检索两路合完就没了痕迹，分不清"向量没召回"与"全文把不相关的顶上来"；
- `claw4j.prompt` 截在 4000 字符，RAG 一轮的提示词必超；提示词/索引/工具清单都没有版本标识。

## Solution

四件事，裁决与代价见 ADR-0063。

| 票 | 事 | 依赖 | 状态 |
| --- | --- | --- | --- |
| 01 | VectorStore 接上观测；检索 span 加 `claw4j.rag.docs`（文件名#段号@分数） | — | resolved |
| 02 | 两路召回各一条 span（`claw4j.rag.lane.*`），带 hits / top_score / 失败 | — | resolved |
| 03 | `prompt.sha256`、`tools.digest`、`rag.index` 三个归因属性 + 可选整份提示词存档 | — | resolved |

## 不做什么

- 不自建向量检索的 span：框架已经给了标准属性，自己写一份等于维护两套语义。
- 不做"模板版本"：模板是代码常量，改它必改 `service.version`；配置改出来的差异在 `prompt.sha256` 里。
- 不做按 trace 动态开内容捕获：要在每轮判断并落标记，成本远大于收益。
- 不默认打开提示词存档：默认不落业务正文，打开时要显式给保留期。
