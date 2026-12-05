# ADR-0071：成本与嵌入的计量出口

**日期**：2026-12-03
**状态**：proposed

## 背景

钱的算法已经有了：`ObservabilityProperties#costOf` 按 `(input − cached) × 输入价 + cached × 命中价 +
output × 输出价` 再乘峰谷因子。价格表在 `application.yml` 的 `observability.pricing` 下，两个 chat 模型。

问题在出口，不在算式：

一、**成本只有一个消费者，是 trace 的 span 属性**。`recordCost` 最后一句是
`span.tag("gen_ai.usage.cost", value)`。同一份数据，token 走的是 Counter（先聚合再导出），采样率调低
也还在；成本挂在 span 上，丢一条 span 就少一笔钱。要看"这个月花了多少"只能进 Langfuse 按 trace 汇总，
或者干脆在 PromQL 里把 token 乘一个常数——那就把价格写在了两处（yml 与 dashboard），改一次要改两遍。

二、**嵌入没有自己的指标**。`BatchingEmbeddingModel` 把多次 embed 的 `promptTokens` 累加进
`EmbeddingResponseMetadata` 就到此为止：没有 Counter、没有 Histogram、没有成本。RAG 冷启动、重建索引、
每次检索前那次 query 向量化，花的钱在指标上一格都看不见。Spring AI 自带的
`EmbeddingModelMeterObservationHandler` 发的是 `gen_ai.client.token.usage`（旧名），本仓的
`ObservationRegistry` 是自建的、只挂了三个 handler，那条不生效。

三、**语义缓存没有观测点**。`SemanticCacheAdvisor` 的 `adviseCall` 只有 `get` → 命中就返回、未命中就
`nextCall` + `set`；`javap` 看过，它不产出 observation、也不往请求上下文写标记。于是"命中率多少、
省了多少钱"在框架外不可见——而缓存命中时这一轮根本没有模型调用，指标上是"没有数据"，与"服务挂了"
长得一样。

## 裁决

### 一、成本发 Counter，名 `gen_ai.usage.cost`，单位 `USD`

**它不是 OTel 标准，这一点要写在代码注释里**：标准明确把成本划在应用层（价格不是技术事实）。
选这个名字的理由只有一个——Langfuse 的 span 属性就叫 `gen_ai.usage.cost`，trace 与 metrics 同名，
看板上一个词通吃，不必解释"这两个是同一件事"。

不写成 `gen_ai.client.inference.usage.cost`：那个前缀是标准正在用的命名空间，编一条进去会被当成
"标准里有这么一条"，而这正是本仓最忌讳的那种看起来对的错。

单位取 `USD` 而不是 `{USD}`：Prometheus 侧实测过 `{token}` 会被渲染成 `__token__`
（`gen_ai_client_inference_usage_input_tokens__token__total`，见
`docs/acceptance/2026-12-02/metrics-buckets/prometheus-stream.txt`）——Micrometer 不认 UCUM 的注解单位。
写 `{USD}` 只会得到一串下划线，写 `USD` 得到 `_usd_total`。

计数器只在 `costOf` 有值时递增：没配价仍然什么都不写，与 span 属性同一条规则（0 会被读成免费）。

### 二、嵌入用标准专属名，不复用 chat 的名字

标准把 `gen_ai.client.operation.duration` 明确划出 inference / embeddings / execute_tool / invoke_agent
之外，各给专属名。嵌入这一侧只有两条，且**都是 Histogram，没有 Counter**：

| 指标 | 类型 | 单位 | 桶 |
| --- | --- | --- | --- |
| `gen_ai.client.embeddings.duration` | Histogram | `s` | 与 chat 同一组（0.01 … 60） |
| `gen_ai.client.embeddings.operation.input_tokens` | Histogram | `{token}` | 与 chat 同一组（1 … 67108864） |

所以嵌入的"总量"靠直方图的 `_sum`，不另发明一个 Counter 然后自称标准。标签沿用 chat 那套
（`gen_ai.operation.name=embeddings` / `gen_ai.provider.name` / `gen_ai.request.model`）。

嵌入成本走同一个 `costOf`：价格表加一条 `text-embedding-v4`（`$0.07`/百万输入 token，阿里云百炼
价格页；北京站 0.5 元/百万同档），输出价为 0。

一开始没敢配：`pricing-windows` 原来是全局的，`factorAt` 只看时刻、不看模型，夜里那条通义 embedding
会按 DeepSeek 的错峰价减半——错的数比没有更坏。后来补了 `PricingWindow.models`：空表示对所有模型
生效（与加这个字段之前完全一样），填了就只对名单里的生效。于是 `off-peak` 只点名两个 DeepSeek 模型，
嵌入按标价。

窗口里出现价格表没有的模型名 → 启动失败。拼错一个名字不会报错、只会让那一档永远不匹配，症状是
"账单一倍"，而没人会想到配置。

### 三、语义缓存用 `claw4j.*` 前缀，装饰 `SemanticCache` 一层

两个计数器，不设 baseUnit（注解单位会变成下划线，不如不要）：

- `claw4j.semantic_cache.lookups`，tag `outcome=hit|miss`
- `claw4j.semantic_cache.stores`

实现是给 `SemanticCache` 包一层：`get` 返回空记 miss、有值记 hit，`set` 记 store，其余转发。
**这不是"自研执行能力"**——命中判定仍然完全由框架的 `get` 返回决定，我们只数它的返回；
包一层是因为框架没有给观测点（见背景第三条），而换成 observer 需要改调用链，代价更大。

前缀不用 `gen_ai.` 的理由与第一条相反：语义缓存不是 GenAI 标准的操作，借那个命名空间同样会被误读。

## 代价

- **同一条数据两条通道**：Counter 与 span 属性可能不一致（span 被采样丢掉时 Counter 仍在）。这是
  想要的——Counter 回答"一共花了多少"，span 回答"这一轮花了多少"。
- **装饰器是一层壳**：框架给 `SemanticCache` 加方法时这里会编译失败。比静默漏数好。
- **嵌入的 `_sum` 是近似**：直方图的 sum 是浮点累加，与 Counter 的整型总量在极大值下会有舍入差。
  标准就这么定的，不另造 Counter 去"修正"。

## 不做什么

一、**按会话 / 用户 / 场景落库**（用户 2026-12-03 裁决：先不做）。补法有三种，各有代价：放
`ai_session` 会跟着 `expires_at` 被 `SessionExpirySweep` 删掉（月度账跟着会话消失）；放独立表要
多一张表加一套留存；放指标则要按用户打标签，基数随用户数涨。三条都还没拍。

二、**rerank 计量**。`qwen3-rerank` 是第三个花钱的地方（`RagProperties` 里直接调供应商 HTTP），
现在完全没有计量：不在 chat、也不在 embedding。本次不动，记在这里。

三、**模型路由**（把改写、意图识别交给小模型）。没有多模型路由层，接第二档模型是架构决定。
