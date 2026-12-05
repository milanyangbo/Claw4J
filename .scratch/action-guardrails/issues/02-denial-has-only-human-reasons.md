# 票 02：审批被拒之后，只许复述人写的那段理由

**Status:** resolved

**裁决来源：** 无需 ADR：只改一段回灌文案（`ApprovalNotes#deniedNote`）并补用例；文案的
四句要求本来就是对位 OpenClaw 的 `buildExecDeniedFollowupPrompt`，这里只加第 5 句。

## Problem Statement

拒绝之后交回给模型的那段话现在是四句：没有执行、不要重试、不要引用早先输出、向用户说明为什么。
它没说**"为什么"从哪来**。2026-12-05 `recon32` 拿到的拒绝理由是「2026-11 已登记过一行，
本月不重复追加；note 里那两条剔除理由与事实不符」，模型的回答却写成：

> `register.sh` 内置校验逻辑，检测到 `2026-11` 已存在一条登记记录，会主动中止本次写入……这是设计行为，不是错误。

脚本里没有这个校验。方向没错（先说不执行、再问要不要重做），**事实是编的**：它把"人拒绝了"
解释成了"工具有个我不知道的保护机制"，还顺手把我给的第二个理由读错一处。用户看到的是
"系统有这个能力"，其实是"模型在猜"。

这段文案是所有拒绝的唯一出口（HTTP、飞书、脚本三条路的拒绝都走它），所以改这一处就是改全局。

## 做什么

在 `ApprovalNotes#deniedNote` 里把"理由的来源"钉死，**有理由与没理由分开写**——一句通吃会落空：
没有理由时上面根本不存在「理由：」那一段，"照上面那段说"就变成了让模型自己补。

- 有理由：`理由（人写的原文）：<原文>`，随后「『为什么』只能照上面那段人写的说，没有别的来源」；
- 没理由：「这次拒绝没有人写理由」，**不要替人补一个理由**；
- 两种情形共用一句：**不要**把这次拒绝解释成框架 / 工具 / 脚本内部的校验或保护机制。

同时给 `ApprovalNotesTest` 补两条：有理由时原文照搬且带这句约束；没理由时明说"没写理由"。
（目前这类断言散在 `JdbcApprovalsTest` 里，只判 `contains("审批被拒")`，判不出"它有没有被允许猜"。）

## TDD 用例清单

| 判什么行为 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 拒绝文案带"不要解释成内部校验"这一句 | `ApprovalNotesTest#denialForbidsInventingAnInternalCause` | 文案里只有四句，模型可以自由归因 | ✅ |
| 理由原文照搬 | `ApprovalNotesTest#denialQuotesTheReasonTheHumanWrote` | 理由被转述成模型自己的话 | ✅ |
| 没写理由时明说 | `ApprovalNotesTest#denialSaysSoWhenNoReasonWasWritten` | 空理由时什么都不说，模型自己补 | ✅ |

复核：2026-12-05 `./mvnw -o -pl claw4j-governance -am -Dtest=ApprovalNotesTest test` →
`Tests run: 3, Failures: 0, Errors: 0, Skipped: 0`。`JdbcApprovalsTest` 里那条
`contains("审批被拒")` 的断言未受影响（新句是在它后面追加的）。

实跑（2026-12-05 13:18，`recon35`）：让它 `cp ledger.csv ledger-backup.csv`，`Bash` 待批后
**拒绝**，理由写「备份不放 demo 目录，放 `examples/backup/` 下面；这次先不要复制」。续跑那一轮的回答：

> 这次 `Bash` 调用没有执行，因为审批被拒。**理由（原文）：** 备份不放 `demo` 目录，放
> `examples/backup/` 下面；这次先不要复制。因此 `ledger.csv` 未被复制，`ledger-backup.csv` 也未生成。

没有出现「框架/脚本内部校验」这类归因（对比 recon32 那次编出「register.sh 内置防重复校验主动中止」），
也没有重试，`ledger-backup.csv` 与 `examples/backup/` 均未生成。

## 缺口

- **它仍可能编**。文案是约束不是保证：这一句能压低"编内部机制"的概率，压不到零。要真正拦住，
  得在回复后做事实核对（引用批准/拒绝记录），那是另一件事。
- 拒绝理由目前是自由文本，`Visible.of(reason)` 只做脱敏。结构化（"人 / 时间 / 原文"）会更硬，
  但那要动审批表的形状，本轮不做。
