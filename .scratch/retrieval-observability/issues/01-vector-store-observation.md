# 01: VectorStore 接上观测，检索 span 带上命中文档

**What to build:** `knowledgeVectorStore` 建 `PgVectorStore` 时传入容器里的 `ObservationRegistry`；
自建的 `claw4j.rag.retrieve` span 加 `claw4j.rag.docs`（`文件名#段号@分数`，前 5 段）。

**裁决：** [ADR-0063](../../../docs/adr/0063-retrieval-observability.md)

**Blocked by:** —

**Status:** resolved

## 做什么

- `RagAutoConfiguration#knowledgeVectorStore` 增加 `ObjectProvider<ObservationRegistry>` 参数，
  `.observationRegistry(...)` 传进去；没有注册表时按 `NOOP`（与链上其它处一致）。
- `KnowledgeRetrievalPipeline` 在 `injected` 非空时写 `claw4j.rag.docs`：
  `文件名#段号@分数`，逗号分隔，前 `SCORES_IN_SPAN` 段，没有 metadata 的段落退回文档 id。
- **不看 `capture-content`**：文档标识是"命中了哪几篇"的答案，不是正文。关掉内容捕获时
  最需要的恰恰是它。正文一个字都不进这个属性。
- 启动日志补一句：向量检索的观测接没接上（这一层出过"以为接了、其实 NOOP"的坑）。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 建出来的 VectorStore 用的是容器里那个观测注册表 | `RagObservationTest#vectorStoreUsesTheApplicationRegistry` | 不传时字段是 `ObservationRegistry.NOOP`（框架 builder 的默认值） | ✅ |
| 没有注册表时退回 NOOP，不抛 | `RagObservationTest#missingRegistryFallsBackToNoop` | 同上：两处都读得到 NOOP，分不清"传了"与"没传" | ✅ |
| 检索 span 带命中文档标识，且只有文件名与段号（整串比对，拼了正文就不等） | `RetrievalSpanTest#spanCarriesInjectedDocuments` | 只有 `claw4j.rag.scores`，没有 `claw4j.rag.docs` | ✅ |
| 没有出处 metadata 的段落退回文档 id，不写空串 | `RetrievalSpanTest#documentsWithoutCitationFallBackToId` | 属性不存在；写成空串会被读成"这一段没有来源" | ✅ |

## 缺口

- 框架的 `PgVectorStore` 不暴露 `ObservationRegistry` 的 getter，第一条用例只能照字段名反射读。
  升级后字段改名，这条会红——那正是它该红的时候。

复核：2026-12-02 `./scripts/verify.sh` 全绿。
