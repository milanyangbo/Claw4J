# ADR-0063 检索的观测与回答的可回放

日期：2026-12-02
状态：accepted

## 背景

模型层、Embedding 层、工具层的观测是齐的：`ChatModel` / `EmbeddingModel` / 工具各自有 span，
token、耗时、入参、返回都在。缺的三处在**检索**与**归因**：

1. `knowledgeVectorStore` 建 `PgVectorStore` 时没传 `observationRegistry`。`AbstractVectorStoreBuilder`
   的构造器把默认值写成 `ObservationRegistry.NOOP`（1.1.5 字节码 offset 5–8 可验），所以向量检索
   一条 span、一个指标都没有。同一件事在 embedding 上已经踩过（`EmbeddingObservationTest` 的注释
   留着那次现场），这是第二次。
2. 检索 span 上只有条数与分数（`claw4j.rag.scores`），没有"命中了哪几篇"。分数看得出高低，
   看不出"排第一的是旧版制度而不是当前合同"——而那正是最常见的错答成因。
3. 混合检索的两路（向量 / 全文）在 `HybridDocumentRetriever` 里合完就没了痕迹。融合分是
   0.7×向量 + 0.3×全文，事后无法回答"是向量没召回到，还是全文把不相关的顶上来"。
4. `claw4j.prompt` 截在 4000 字符（头 1200 / 尾 2600）。开 RAG 的一轮注入 8 段 800 token 的块，
   提示词必然超过这个长度，中间那段被吃掉。于是"模型当时看到了什么"只能答到 4000 字符，
   而提示词、索引、工具清单三样都没有版本标识，`代码没变、答案变了` 无法归因。

## 可选方案

**A. 只补 `observationRegistry`，其余靠现有 span 拼。** 改动最小，但第 2、3 条缺的信息
（哪几篇、哪一路）本来就不在任何地方，拼不出来。

**B. 自建一条检索全链路埋点，不用框架的 VectorStore observation。** 控制力最强，代价是
框架已经给了 `db.collection.name` / `db.response.returned_ids` 这些标准属性，自己写一遍等于
维护两份语义，而下次框架升级它们会对不上。

**C. 接上框架的 VectorStore observation，在自建的检索链上补"文档标识"与"两路分摊"，
并把提示词做成可定位（哈希 + 版本）。**

## 裁决

选 C。四件事：

1. **`knowledgeVectorStore` 传 `observationRegistry`**。框架给的 span 与指标（集合名、topK、
   返回条数、耗时）直接拿来用；自建的 `claw4j.rag.retrieve` 不退场，它管的是"融合之后"。
2. **检索 span 加 `claw4j.rag.docs`**：`文件名#段号@分数`，前 5 段。与 `claw4j.rag.scores`
   并存而不替代——分数是趋势，文档是归因，两个都要。**不看 `capture-content`**：文档标识
   不是正文，它是"命中了哪几篇"的答案；关掉内容捕获时最需要的恰恰是它。
3. **两路各起一条 span**（`claw4j.rag.lane.vector` / `claw4j.rag.lane.keyword`），带
   `hits`（这一路返回几条）、`top_score`、失败与否。融合分保留原样：它已经在
   `claw4j.rag.scores` 里，两路 span 回答的是另一个问题——哪一路给了东西。
4. **可定位而非可回放**：`claw4j.prompt.sha256`（整份提示词的摘要）、`claw4j.tools.digest`
   （发给模型的工具清单摘要）、`claw4j.rag.index`（索引身份：模型/维度/上次同步时刻/段数）。
   再加上**可选的整份提示词存档**（`claw4j.prompt-archive.*`，默认关），存档行按
   `AuditLedger` 同一口径清理（30 天 + 10 万行）。

第 4 条里"模板版本"不做：提示词模板是代码常量，改它必然改构建产物，`service.version` 已经
覆盖；由配置项（`answer.instructions`）改出来的差异会体现在 `prompt.sha256` 上。再加一个
模板摘要等于给同一件事记两遍。

## 代价

- **多一条 span 与一条指标**（VectorStore）。采样率不变，但 span 数会涨一截；控制台出口
  每轮会多几行。
- **`claw4j.rag.docs` 是文件路径**：路径里可能带业务信息（客户名、项目名）。选它是因为
  排查时第一个要看的就是文件名；脱敏留给部署（目录命名本身不该带客户名）。
- **两路 span 会增加一次 observation 创建**，可忽略，但它是每轮检索都发生的。
- **存档默认关**：默认不落业务正文。打开要同时给保留期——没给就启动失败，而不是替部署
  拍一个数。打开后每轮多一次 INSERT，失败只 WARN，不影响回答。
- **`prompt.sha256` 会让"两次输入是否相同"变得可判**，但它也意味着：同一份输入在不同部署
  上是同一个哈希，跨部署比对时可以反推"是不是同一段业务数据"。这属于可接受的信息量。

## 退场条件

- 框架的 VectorStore observation 在升级后不再写 `db.collection.name` / 返回 id：改为在
  `HybridDocumentRetriever` 的向量那一路自己记，不再依赖框架属性。
- 两路 span 的数量在真实流量下成为采样负担（比如检索被高频调用且每轮两次 observation）：
  合并成 `claw4j.rag.lanes` 一个属性，值形如 `vector=8/0.82,keyword=5/0.61`。
- 存档打开后清理跟不上（表持续增长超上限）：把清理从 `@Scheduled` 改到与审计同一个任务里，
  或退回到只存哈希。
