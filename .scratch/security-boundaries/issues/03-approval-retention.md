# 03: 审批表加留存，冻结件不脱敏

**What to build:** `claw4j_run.approval_request` 按审计同口径留存（30 天 / 10 万行），到点删、超上限按 seq 删。
冻结件保持原样——它是执行时逐字符比对的那份参数，脱敏就批完执行不了。

**裁决：** [ADR-0069](../../../docs/adr/0069-external-content-and-approval-retention.md)

**Blocked by:** —

**Status:** open

## 做什么

1. **`ApprovalProperties` 加两个字段**：`retention`（默认 `Duration.ofDays(30)`）、`maxRows`
   （默认 `100_000`）。两个都必须为正，非正数在 `@PostConstruct` 里抛——"永远不清"不是选项，
   那张表只会一直长。
   - 注意这是可变类（不是 record），加 setter 即可，构造面不变；`ApprovalPropertiesTest` 已有的
     三组断言不用改，新增一组默认值断言。

2. **`JdbcApprovals` 加清理**：照 `AuditLedger.prune()` 的形状。
   - 两条 SQL：按 `requested_at < now() - ?` 删；按 `seq <= (select seq … offset :maxRows limit 1)` 删。
   - 触发时机与 `AuditLedger` 一致：每登记 500 条清一次（`PRUNE_EVERY`），不在热路径上每次都删。
   - 清理失败**不能让登记失败**：记一条 WARN，继续。

3. **迁移不需要**：那张表已经有 `requested_at` 与 `seq`，只加清理逻辑。

4. **`frozen_plan` / `principal_snapshot` 不动**，在票面与 ADR 里写明理由（脱敏 → 比对失败 →
   "批了却执行不了"）。README 的 C2/C4 各加一句：审批行 30 天后会消失，要长期留就导出。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 过期的审批行被删掉 | `ApprovalRetentionTest#purgesRowsOlderThanRetention` | 没有清理逻辑，插两条再删零条 | ❌ |
| 超过行数上限按 seq 删最旧的 | `ApprovalRetentionTest#capsRowsAtConfiguredMaximum` | 同上 | ❌ |
| 默认保留期是 30 天、上限 10 万 | `ApprovalPropertiesTest#retentionDefaultsMatchTheAuditLedger` | 现在没有这两个属性 | ❌ |

复核：待跑

## 缺口

- **清单里没有"冻结件加密"**：要做得多一把密钥（KMS / pgcrypto）与轮换策略，本票只缩短暴露时间。
- **`principal_snapshot` 内容没审过**：它是登记那一刻的身份快照，字段由 `Principal` 决定；本票不裁剪，
  但它是 PII 的一个潜在来源，需要单独看一次。
- **表里可能有比 30 天更该留的行**：被拒（`denied`）的单子在追责时比过期的更有价值，本票一视同仁地删。
  要区别对待就按 `status` 分档，那是下一步。
