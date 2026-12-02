# 03: 提示词哈希、三处版本号与整份提示词存档

**What to build:** 让"同一个问题两次答案不一样"可归因：`claw4j.prompt.sha256`、`claw4j.tools.digest`、
`claw4j.rag.index` 三个属性；外加**可选**的整份提示词存档（默认关，开启时按审计口径清理）。

**裁决：** [ADR-0063](../../../docs/adr/0063-retrieval-observability.md)

**Blocked by:** —

**Status:** resolved

## 做什么

- `LlmContentObservationHandler` 在 ChatModel 那层（真正发出去的那份提示词）写
  `claw4j.prompt.sha256`：整份提示词的 SHA-256 前 16 位十六进制。**不看 `capture-content`**——
  哈希不是内容，它是"两次输入是否相同"的唯一判据。
- 同一层写 `claw4j.tools.digest`：这一轮发给模型的工具名排序后取 SHA-256 前 16 位。
  工具清单不受 `service.version` 覆盖（它来自配置与插件），只有摘要能说明"这个部署给了哪些工具"。
- 检索 span 写 `claw4j.rag.index`：`段数@上次同步时刻`。索引重建会改它，"代码没变答案变了"
  里"索引换了"这一半就有着落。
- 整份提示词存档（`io.github.claw4j.domain.port.PromptArchive` + governance 的
  `JdbcPromptArchive`，表 `claw4j_run.prompt_archive`）：
  - **只在 span 放不下时写**（`prompt.chars > 4000`）。存档的理由就是补上被截断的那部分，
    短提示词 span 里已经全了，不该为它多一次 INSERT。
  - 按 `execution_id` 覆盖：一轮工具循环里多次调模型，最后写进去的是"给出最终答案"的那次。
  - `claw4j.prompt-archive.enabled` 默认 **false**：不默认把业务正文落库。
  - 保留期与条数上限默认取 `AuditLedger` 同一口径（30 天 / 10 万行），可配；
    配成非正数**启动失败**——宁可起不来，也不留一张只涨不删的表。
  - 写失败只 **DEBUG**，不影响这一轮回答：观测是旁路，不能成为失败原因。用 DEBUG 不用 WARN，
    是因为它每轮都会试，库短暂连不上会刷满日志。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 同输入同哈希、换一个字就变 | `PromptReplayTest#digestIsStableAndFollowsInput` | 属性不存在 | ✅ |
| 工具清单变了摘要跟着变；乱序不影响 | `PromptReplayTest#toolDigestFollowsTheToolSet` | 属性不存在 | ✅ |
| 检索 span 带索引身份 | `RetrievalSpanTest#spanCarriesIndexIdentity` | 属性不存在 | ✅ |
| 索引还没同步完时不写这一条，也不写 `unknown` | `RetrievalSpanTest#absentIndexIdentityIsNotWritten` | 写 `unknown` 会把"没装"与"没同步完"混成一档 | ✅ |
| 取索引身份抛错不影响检索 | `RetrievalSpanTest#failingIdentitySupplierDoesNotBreakRetrieval` | 归因失败被当成了检索失败 | ✅ |
| 短提示词不落库（span 里已经有全文） | `PromptReplayTest#shortPromptIsNotArchived` | 没有存档这回事 | ✅ |
| 没有执行编号不落库（存了也取不回来） | `PromptReplayTest#promptWithoutExecutionIdIsNotArchived` | 同上 | ✅ |
| 超长提示词按执行编号覆盖写，一轮只留一行 | `JdbcPromptArchiveTest#sameExecutionIdOverwrites` | 追加写会让行数随工具轮数翻倍 | ✅ |
| 存档写失败不影响回答 | `PromptReplayTest#archiveFailureDoesNotThrow` | 观测的失败变成回答的失败 | ✅ |
| 清理按保留期删旧行，新的留着 | `JdbcPromptArchiveTest#pruneRemovesExpiredRows` | 没有清理，表只涨不删 | ✅ |
| 超过行数上限删最旧的，删到正好剩上限 | `JdbcPromptArchiveTest#pruneRemovesOldestBeyondTheLimit` | 用"比第 N 新的还旧"会因时间戳撞车删不动 | ✅ |
| 保留期配成 0 或负数、上限配成 0：绑定期就失败 | `JdbcPromptArchiveTest#nonPositiveRetentionFailsAtStartup` | 夹成 30 天等于替部署改了保留承诺 | ✅ |

## 缺口

- 存档只在"超长"时写。一轮问答里若模型只调了一轮、提示词又短于 4000 字符，存档表里没有这一行——
  这是刻意的：那种情况 span 里已经有全文，重复存一遍只增加暴露面。

复核：2026-12-02 `./scripts/verify.sh` 全绿。
