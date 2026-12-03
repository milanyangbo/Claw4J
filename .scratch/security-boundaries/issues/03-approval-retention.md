# 03: 审批表加留存，冻结件不脱敏

**What to build:** `claw4j_run.approval_request` 按审计同口径留存（30 天 / 10 万行），到点删、超上限按 seq 删。
冻结件保持原样——它是执行时逐字符比对的那份参数，脱敏就批完执行不了。

**裁决：** [ADR-0069](../../../docs/adr/0069-external-content-and-approval-retention.md)

**Blocked by:** —

**Status:** resolved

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
| 过期的审批行被删掉 | `JdbcApprovalsTest#purgesRowsOlderThanRetention` | 没有清理逻辑，插两条再删零条 | ✅ |
| 超过行数上限删最旧的 | `JdbcApprovalsTest#capsRowsAtConfiguredMaximum` | 同上 | ✅ |
| 默认保留期是 30 天、上限 10 万 | `ApprovalPropertiesTest#retentionDefaultsMatchTheAuditLedger` | 现在没有这两个属性 | ✅ |
| 留存配成 0 或负 → 拒绝启动 | `ApprovalPropertiesTest#refusesNonPositiveRetention` | 同上 | ✅ |

复核：2026-12-03 `./mvnw -o -pl claw4j-governance -am test -Dtest='ApprovalPropertiesTest,JdbcApprovalsTest'`
5/5 与 15/15 绿（真库 + 真迁移）。

**用例没放独立文件**（原计划 `ApprovalRetentionTest`）：清理与登记是同一个类的两半，拆两个文件等于两套
建库夹具。文件数上限现在是 30，不是被限额逼的。

## 缺口

- **清单里没有"冻结件加密"**：要做得多一把密钥（KMS / pgcrypto）与轮换策略，本票只缩短暴露时间。
- **`principal_snapshot` 内容没审过**：它是登记那一刻的身份快照，字段由 `Principal` 决定；本票不裁剪，
  但它是 PII 的一个潜在来源，需要单独看一次。
- **表里可能有比 30 天更该留的行**：被拒（`denied`）的单子在追责时比过期的更有价值，本票一视同仁地删。
  要区别对待就按 `status` 分档，那是下一步。

## 真库抓出来的两个坑（都不是想出来的）

**1. 这张表没有 `seq`。** 照抄 `AuditLedger` 那条 `where seq <= (select seq … offset N limit 1)` 会报
`column "seq" does not exist`——`seq` 是 `audit_event` 的 bigserial 主键，`approval_request` 的主键是
`id varchar(64)`。而清理逻辑**自己吞异常**（记 debug、不让登记失败），所以症状是「一条都没删、不报错」，
单测第一条就红在"期望 2 实际 3"。改成按 `(requested_at, id)` 行值比较：同一毫秒登记的两条靠 id 定序。

**2. `offset N limit 1` 取到的是边界那条，比较得用 `<=` 不是 `<`。** 写成 `<` 等于"删第 N+2 条起"，
于是每次清理都删不掉东西——同样不报错。先在真库上单独跑那条 SQL 才看出来（`DELETE 0`）。
