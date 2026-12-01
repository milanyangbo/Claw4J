Status: resolved

# 索引补齐、FTS 召回、注入收口到 3 条 / 1200 字

裁决：`docs/adr/0036-standing-intent.md`（本轮在它顶部加一条修订记录）。

## 对照结果

拿 `openclaw/openclaw` 的 `src/state/openclaw-agent-schema.sql:770`、
`src/plugin-sdk/memory-core-host-engine-schema.ts` 与
`extensions/memory-core/src/standing-intents-{kernel,model,search,tool}.ts` 逐项核过：

| 项 | OpenClaw | 我们（改前） | 本轮 |
| --- | --- | --- | --- |
| `lifecycle` 索引 | `(status, expires_at, last_fired_at)` | `(status, expires_at)` | 补齐 |
| `scope` 索引 | `(status, channel_scope, sender_scope)` | `(owner, channel_scope, sender_scope)` | 补 `status`，`owner` 留在首列 |
| 全文召回 | `standing_intents_fts` 虚表（SQLite）；Postgres 走 `SearchSchema` | 无 | 表达式 GIN 索引 + `to_tsquery` |
| 候选策略 | 含 CJK 走两趟（索引 + 全量），其余只走索引 | 一律全量 + 字面 | 同它：含 CJK 全量，否则先 FTS |
| 注入条数 | `INTENT_INJECTION_MAX_COUNT = 3` | 无上限 | 3 |
| 注入字数 | `INTENT_INJECTION_MAX_CHARS = 1200` | 600 | 1200 |
| `trigger_embedding` | 有列，代码 0 引用 | 有列，恒 null | 不动 |

`lifecycle` 那一列不是纯对齐：`JdbcStandingIntents` 的候选查询与 `fire` 更新都在 `where` 里带
`last_fired_at + cooldown_seconds <= now`，索引少了它这条过滤只能回表。

`scope` 的 `status` 同理：查询先按 `status='armed'` 与 `expires_at` 筛。`owner` 留在首列是我们与它
唯一的差别，理由是一个库多租户（ADR-0036 决定一）。

## 三个决定

**一、FTS 语义用 OR，不用 AND。** 它是"用户原话里任一实词出现在触发词里"即算候选，再由
`triggerKeywordMatchesPrompt` 做字面校验。`plainto_tsquery` 是 AND（每个词都要在），拿它召回会
一条都召不回，所以拼 `word | word | …` 的 `to_tsquery`。

**二、含 CJK 不做 FTS。** 与它同一个理由：`simple` 配置把无空格的中文整段折成一个 token，
拿它去查召回不到。含 CJK 就全量取候选，靠 `IntentMatcher` 的字面子串判，行为与改前一致。

**三、`trigger_embedding` 仍不写。** 它在 OpenClaw 四个源文件里引用为 0（死列）。这一条写进
ADR，免得下次又被当成待补功能。

## 改动

1. **`V10__standing_intents_search.sql`**：两个 btree 按名字重建（V3 已应用不能回改），
   外加 `create index … using gin (to_tsvector('simple', trigger_keywords))`。
2. **`StandingIntents.eligible(...)`**：多一个 `fullTextQuery` 参数，null 表示不过滤。
3. **`JdbcStandingIntents`**：query 非空时加 `to_tsvector(...) @@ to_tsquery('simple', ?)`。
4. **`IntentMatcher`**：新增 `ftsQuery(text)`（切成词、转义、`|` 连接）与 `needsFullScan(text)`（含 CJK）。
5. **`IntentBlock`**：`MAX_CHARS` 600 → 1200，新增 `MAX_COUNT = 3`。
6. **`PromptComposer`**：按 `needsFullScan` 决定传不传 query。
7. **`BuildContractTest`**：迁移清单同步到 1–10。
8. **ADR-0036**：顶部加修订记录。

## TDD 用例清单

| 判什么行为 | 用例 | 先红的样子 |
| --- | --- | --- |
| `lifecycle` 索引覆盖冷却过滤那列 | `PersistenceSchemaTest#lifecycleIndexCoversLastFiredAt` ✅  | 不写 V10，查列得到 `(status, expires_at)` |
| `scope` 索引首列是 owner、且含 status | `PersistenceSchemaTest#scopeIndexLeadsWithOwnerAndCoversStatus` ✅  | 得到 `(owner, channel_scope, sender_scope)`，列集合不成立 |
| 触发词上有全文索引 | `PersistenceSchemaTest#triggerKeywordsCarryAFullTextIndex` ✅  | 不建 GIN，`pg_indexes` 里找不到 `to_tsvector` |
| 英文原话走 FTS 能召回 | `PersistenceSchemaTest#fullTextQueryRecallsByAnyWord` ✅  | 不拼 OR、用 AND 时召回为空 |
| 含中文不走 FTS | `IntentMatcherTest#chineseTextSkipsFullText` ✅  | `needsFullScan("客户数是多少")` 为 false |
| FTS 查询串按词拼 OR | `IntentMatcherTest#ftsQueryJoinsWordsWithOr` ✅  | 返回 `&` 或原样串 |
| 注入最多 3 条 | `ScheduleToolsTest#intentBlockKeepsAtMostThree` ✅  | 去掉上限，4 条全注入 |
| 整块 1200 字、单条 160 字与上游一致 | `ScheduleToolsTest#intentBlockCapsMatchOpenClaw` ✅  | 常量改成 600 / 99 时红；单条不截断（`contains("…")` 不成立） |
| `trigger_embedding` 仍不写 | `PersistenceSchemaTest#triggerEmbeddingStaysNull` ✅ （既有） | 保持绿，作为「不实现」的反证 |

## 缺口

- **向量语义召回不做**：说了「多少家客户」这类与触发词不同形的说法仍然漏。要做得先定 embedding
  模型与每轮一次调用的成本，另开票。
- **中文没有全文召回**：与它一致（它也不做）。中文靠字面，靠的是"整句全量 + 子串"那条路。

复核：2026-12-01 `./mvnw -o clean verify` 全绿——1097 用例，失败 0 / 错误 0 / 跳过 0。
反例各做一次：移走 V10 → 三条索引用例红（`scope`/`lifecycle`/`fts`）；把 `to_tsquery` 换成
`plainto_tsquery`（AND）→ `fullTextQueryRecallsByAnyWord` 红；把 `MAX_COUNT` 改 99、`MAX_CHARS`
改 600 → 注入两条红。`fullTextQueryRecallsByAnyWord` 在移走 V10 时仍绿，因为它钉的是 OR 语义、
不是索引（没有 GIN 只是顺序扫，结果一样）。
