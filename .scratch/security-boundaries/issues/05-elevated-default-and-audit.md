# 05: `elevated` 收回默认，切换写审计

**What to build:** `allow-from` 默认改成空名单（谁都不许），`local` 模板保留 `*`；每次切换写一行
`elevated.changed` 进 `claw4j_run.audit_event`。

**裁决：** [ADR-0068](../../../docs/adr/0068-http-entry-signature-and-elevated-audit.md)

**Blocked by:** —

**Status:** open

## 做什么

1. **默认值**：`application.yml` 的 `claw4j.tools.elevated.allow-from` 改回 `[]`；
   `application-local.yml.example` 显式写 `["*"]`（演示照旧能跑）。注释写清"空 = 谁都不许"。
2. **审计词表**：`claw4j-agent/src/main/resources/db/migration/V7__elevated_audit.sql`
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
| 默认 profile 下谁都不能提权 | `ConfigDefaultsTest#elevatedAdmitsNobodyByDefault` | 现在 `allow-from` 是 `["*"]`，`allows("anyone")` 为真 | ❌ |
| `local` 模板里仍可提权（演示不被拖慢） | `ConfigDefaultsTest#localTemplateAllowsWildcardElevation` | 模板里没有这一段，要新增 | ❌ |
| 切换成功落一行 `elevated.changed` | `ElevatedAuditTest#writesOneRowPerChange` | 类不存在；现在切换连日志都没有 | ❌ |
| 不在名单时拒且不落审计 | `ElevatedAuditTest#deniedAttemptLeavesNoRow` | 同上 | ❌ |

复核：待跑

## 缺口

- **审计里看不到"提权期间发生了什么"**：`elevated.changed` 只记开关那一刻。要把"这几条命令是提权
  期间跑的"串起来，得让后续的 `tool_action` 行带上当时的档位——那要给 `audit_event` 再加一列，
  本票不做，记在这里。
- **`/elevated` 在流式入口上的行为**没有专门用例：`SlashCommands` 的注释提到过这条漏过一次。
- **`ttl` 到点自动回 `off` 不落行**：只有"人改了"才记，过期是时间到了。要记过期得让清扫器写一行，
  本票不做。
