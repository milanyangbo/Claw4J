# 05: `elevated` 收回默认，切换写审计

**What to build:** `allow-from` 默认改成空名单（谁都不许），`local` 模板保留 `*`；每次切换写一行
`elevated.changed` 进 `claw4j_run.audit_event`。

**裁决：** [ADR-0068](../../../docs/adr/0068-http-entry-signature-and-elevated-audit.md)

**Blocked by:** —

**Status:** resolved

## 做什么

1. **默认值**：`application.yml` 的 `claw4j.tools.elevated.allow-from` 改回 `[]`；
   `application-local.yml.example` 显式写 `["*"]`（演示照旧能跑）。注释写清"空 = 谁都不许"。
2. **审计词表**：`claw4j-agent/src/main/resources/db/migration/V11__elevated_audit.sql`
   —— `audit_event` 的闭合词表要扩三处，缺一处就写不进去：
   - `ck_audit_event_kind`：加 `'elevated'`；
   - `ck_audit_event_action`：加 `'elevated.changed'`；
   - `ck_audit_event_action_status`：加一支 `or action = 'elevated.changed'`（它既不是 `*.started`
     也不是 `*.finished`，现有四支都会把它判失败）。
   不要动 `ck_audit_event_execution_required`：这一行的 `execution_id` 由应用生成
   （`elevated:<ulid>`），否则 `AuditLedger` 会按"没有执行编号"直接跳过。
3. **`AuditAction`**：`claw4j-governance/.../audit/AuditAction.java` 加
   `ELEVATED_CHANGED("elevated", "elevated.changed")`。
4. **写入点**：`SlashCommands#elevatedReply`（`claw4j-agent/.../turn/SlashCommands.java`）——
   它是唯一同时握着发起人、会话键与结果的地方。做法：构造器多收一个可选的
   `ElevationAudit`（函数式接口，`(principal, conversationKey, from, to, until) -> void`），
   `ChatClientAgentPort.Builder` 加一个字段并在 app 装配时接到 `AuditLedger`；
   没接（纯单测）时跳过，记一行 debug。
   - 只记**成功切换**（`on/ask/full/off` 都算），拒（不在名单、部署没开）不记——那是别人的探测，
     不该污染账本。要记就单独加一条 `elevated.denied`，本票不做。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 默认 profile 下谁都不能提权 | `ConfigDefaultsTest#elevatedAdmitsNobodyByDefault` | 现在 `allow-from` 是 `["*"]`，`allows("anyone")` 为真 | ✅ |
| `local` 模板里仍可提权（演示不被拖慢） | `ConfigDefaultsTest#localTemplateAllowsWildcardElevation` | 模板里没有这一段，要新增 | ✅ |
| 切换成功落一行 `elevated.changed` | `ElevatedAuditTest#writesOneRowPerChange` | 类不存在；现在切换连日志都没有 | ✅ |
| 不在名单时拒且不落审计 | `ElevatedAuditTest#deniedAttemptLeavesNoRow` | 同上（判据是 `Result#changed()` 为假） | ✅ |
| 这行真能写进审计表（三处 check 都扩到了） | `ElevatedAuditTest#theRowSurvivesTheCheckConstraints` | 漏扩任何一处，行写不进去而切换不报错 | ✅ |

复核：2026-12-03 `ElevatedAuditTest` 3/3 绿（含真库 + 真迁移），`ConfigDefaultsTest` 与
`SessionMemoryTest` 全绿。第三条是这一票最容易"看起来做完了"的地方——`kind` / `action` /
`action_status` 是三处独立的闭合词表，只扩两处的话 `INSERT` 直接被库拒，而 `AuditLedger` 把写失败
记成自己的计数、不抛给调用方。

## 缺口

- **审计里看不到"提权期间发生了什么"**：`elevated.changed` 只记开关那一刻。要把"这几条命令是提权
  期间跑的"串起来，得让后续的 `tool_action` 行带上当时的档位——那要给 `audit_event` 再加一列，
  本票不做，记在这里。
- **`/elevated` 在流式入口上的行为**没有专门用例：`SlashCommands` 的注释提到过这条漏过一次。
- **`ttl` 到点自动回 `off` 不落行**：只有"人改了"才记，过期是时间到了。要记过期得让清扫器写一行，
  本票不做。
- **不记通道**：`audit_event.channel` 有约束只允许消息行使用（`ck_audit_event_channel_message_only`），
  所以查不到这次提权是从飞书还是 HTTP 来的。要追得单独给它开一列，或者把通道编进 `detail`。
- **加了一列 `detail`（varchar 200）**：原票面只说要扩三处词表。`<from>-><to> until <ISO>` 没有
  合适的既有列可放——`reason_code` 是消息行的闭集、`args_digest` 是参数指纹，塞进去会让两列同时
  不可信。这一列只有 `elevated.changed` 用。

## 一个被门禁抓出来的坑：迁移版本号要全局扫

我按 `claw4j-agent` 目录里最大的号（V6）往下续，建了 `V7__elevated_audit.sql`。但 Flyway 找的是
**所有 classpath 上的 `db/migration`**，而 `claw4j-toolaccess` 已经有 `V7__tool_index.sql`。
症状是整个 app 模块起不来：`Found more than one migration with version 7`，牵连 8 个测试类、40 多
条用例。全局最大是 V10，改成 `V11__elevated_audit.sql` 之后才通。

下次加迁移前先跑 `find . -path "*/db/migration/V*.sql" | sed 's#.*/##' | sort -V | tail -3`，
不要只看本模块。
