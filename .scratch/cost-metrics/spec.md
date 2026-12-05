Status: resolved

# 成本与嵌入的计量出口

## Problem Statement

钱的算式已经有了（`ObservabilityProperties#costOf` + yml 价格表 + 峰谷因子），断的是下游出口：

- **成本只挂在 span 属性上**（`gen_ai.usage.cost`），丢一条 span 就少一笔钱。同一份 token 走的是
  Counter，采样率调低也还在。要按月按模型看成本，只能进 Langfuse 或把价格再抄进 PromQL。
- **嵌入完全没有指标**：`BatchingEmbeddingModel` 把 usage 累加进 metadata 就结束，冷启动、重建索引、
  每次查询的向量化都不进任何指标；Spring AI 自带的那条是旧名，且本仓自建 registry 没挂它。
- **语义缓存没有观测点**：命中时这一轮没有模型调用，指标上是"没有数据"，与"服务挂了"一个样。

## Solution

裁决与代价见
[ADR-0071](../../../docs/adr/0071-cost-and-embedding-meters.md)：成本发 Counter（`gen_ai.usage.cost`，
单位 USD，非标准但同名于 Langfuse）；嵌入用标准专属名（两条 Histogram，没有 Counter）；语义缓存用
`claw4j.semantic_cache.*` 并装饰 `SemanticCache` 一层。

| 票 | 事 | 依赖 | 状态 |
| --- | --- | --- | --- |
| 01 | 成本进 Counter | — | resolved |
| 02 | 嵌入两条标准指标 + 语义缓存 hit/miss | — | resolved |
| 03 | 错峰窗口按模型绑定，嵌入价这才敢填 | 01 | resolved |

## 不做什么

- **按会话 / 用户 / 场景落库**（用户 2026-12-03 裁决）：三种放法各有代价（跟会话一起过期被删、
  多一张表加留存、按用户打标签涨基数），都还没拍。
- **rerank 计量**：`qwen3-rerank` 是第三个花钱的地方，直接调供应商 HTTP，不在本次范围。要做得先决定
  它算不算"模型调用"（它没有 usage 字段可读，只能按条数×平均 token 估）。
- **模型路由**：没有多模型路由层，接第二档模型是架构决定。
- **不做成本预算与告警**：那是部署方的看板与告警规则，不是应用的职责；应用只负责把数吐出去，
  并且缺价时不吐假数。
