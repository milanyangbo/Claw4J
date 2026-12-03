# 09: 提权默认开，`allow-from` 的 `*` 变成显式通配

**What to build:** `claw4j.tools.elevated.enabled` 默认 `true`、`allow-from` 默认 `["*"]`，
并且 `"*"` 真的表示"谁都能提权"。**现在写 `"*"` 不生效**：`ElevatedProperties#allows` 是精确匹配
（`allowFrom.contains(userId)`），它只会允许一个名字真叫 `*` 的用户——那样"打开"就只是字面打开。

**裁决：** [ADR-0067](../../../docs/adr/0067-defaults-all-on.md)

**Blocked by:** —

**Status:** resolved

## 做什么

1. **`ElevatedProperties#allows` 认通配**：`allowFrom` 含 `"*"` 时对任何非空 `userId` 返回 true。
   语义与 `claw4j.channel.*.users` 的 `"*"` 对齐（那里已写明「显式写下的谁都行」），
   并在 javadoc 里写清：`*` 是显式通配，不是"没配"。
2. `application.yml`：`enabled: ${CLAW4J_ELEVATED_ENABLED:true}`、`allow-from: ["*"]`。
   注释写清三件事：提权是**会话级**（只这一段）、`ttl: 30m` 到点回 off、`/elevated full` 会跳过审批。
3. `ElevatedCommand` 里那句"你不在提权名单里"的分支保留：显式写具体名单的部署还会走到它。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 名单含 `*` 时任何人都能过 | `ElevatedPropertiesTest#wildcardAllowsAnyUser` | 现在 `contains(userId)` 精确匹配，任何真实用户名都返回 false | ✅ |
| 名单写具体名字时仍然只放行那个人 | `ElevatedPropertiesTest#exactNameStillAllowsOnlyThatUser` | 现在就是，守 | ✅ |
| 名单为空仍然是谁都不许（不是"人人能提权"） | `ElevatedPropertiesTest#emptyRosterAllowsNobody` | 现在就是，守——防止把"空=通配"写错 | ✅ |
| 默认 profile 绑完 `enabled=true` 且名单是 `["*"]` | 原 `ConfigDefaultsTest#elevatedOnWithWildcardByDefault` | 现在是 false + 空名单 | ⏳ |

复核：待跑

## 缺口

- **`enabled=false` 时 `*` 不生效**：判据是 `enabled && ...`，关掉就是谁都不能，本票不改这个优先级。
- **提权不做二次确认**：`/elevated full` 一句话就生效。要不要加"真的一句确认"，是产品决定，
  本票不做（`ttl: 30m` 是现有的唯一兜底）。
- **`["*"]` 这个默认值在 2026-12-03 被收回**（ADR-0068 裁决二，票 `security-boundaries/05`）：
  它让任何能发消息的人都发得出 `/elevated full`，而 `full` 就是"这一段不再问人"——等于审批能被使用者
  自己关掉。现在全局默认空名单、`local` 模板保留 `["*"]`。原来那条断言（`elevatedOnWithWildcardByDefault`）
  随之作废，替身是 `ConfigDefaultsTest#elevatedAdmitsNobodyByDefault` 与
  `#localTemplateAllowsWildcardElevation`（一条守"默认拒绝"，一条守"演示照旧能提权"）。
  `allows()` 认 `*` 这条实现保留——只是默认不再用它。
