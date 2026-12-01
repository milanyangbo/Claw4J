# 票 06：`consumed_by` 的列注释改成「批准人」

**Status:** resolved

**裁决来源：** ADR-0053 裁决 2（批准即消费）的直接后果。改的是注释文本，**不动列定义、不加字段**。

## 一句话

票 02 之后「用掉」这个动作就是批准本身，写进 `consumed_by` 的是**批准人**；
而列注释还停在旧模型里写着「谁兑现的」。读库的人照着注释理解，会以为还有一个独立的兑付方。

## 事实

- `CLAIM_ALLOWED_SQL` 在落 `allowed` 的同一条语句里写 `consumed_at = now(), consumed_by = ?`，
  这个 `?` 是 `approver`（批准人），不是执行者。
- `V5__run.sql:182` 的注释是「谁兑现的。与 consumed_at 成对：只知道时间不知道人，出事时还是要翻日志」。
- `JdbcApprovals:79` 的 javadoc 自己承认了偏移，并写着「改注释要一次迁移，留到下次」——本票就是那个"下次"。
- 执行身份另有出处：审计行的 `approval_id` 能顺着找回那条批准，发起人在 `owner` / `principal_snapshot`。
  所以注释要顺手说清「执行的是发起人」，否则补完注释反而更容易误解。
- 约束不改：`ck_approval_request_consumed` 只允许 allow-once 带消费时间，与注释无关。

## 方案

新增 `claw4j-agent/src/main/resources/db/migration/V9__approval_consumed_by_comment.sql`，
只有一句 `comment on column`：

```
comment on column claw4j_run.approval_request.consumed_by is
    '谁批准并把这条一次性授权用掉的（批准那一刻即消费，ADR-0053）。不是执行者：执行用 owner 的身份，'
    '审计按 approval_id 回到这一行';
```

同时删掉 `JdbcApprovals:79` 那段 javadoc 里的「与列注释（「谁兑现的」）有一点语义偏移，改注释要一次迁移，留到下次」，
换成一句"注释见 V9"。

**不做的**：不加列、不改 CHECK、不回填数据、不改 `V5`（已应用的迁移一律不改）。

## TDD 用例清单

| 判什么行为 | 用例名 | 先红的样子 |
| --- | --- | --- |
| 库里的列注释说的是批准人，不是"兑现人" | `PersistenceSchemaTest#theConsumedByColumnSaysWhoApprovedIt` ✅ | 先不写 V9 只写这条用例：查 `obj_description` 得到旧文案「谁兑现的」，断言「批准」不成立 → 红；补上 V9 转绿 |
| 迁移之后审批表结构没变（没有多列、约束照旧） | `PersistenceSchemaTest#approvalRequestPinsItsStatusAndDecision`（既有） ✅ | 这条本来绿；它在这里是"只改注释"的反证——谁顺手加了列或改了约束，它会红（本票复核时跑一次即可） |

复核：2026-12-01 `./mvnw -o clean verify` 全绿——1089 用例，失败 0 / 错误 0 / 跳过 0（原 1082 + 本票新增）。

## 缺口

- Flyway 的校验和：`V5` 不动，所以已有库不受影响；`V9` 是纯 `comment on`，可重复执行无副作用，
  但它仍是版本化迁移——**已经升过 V8 的库会多一条 V9**，这是预期。
- `PersistenceSchemaTest` 之前没有断言过任何列注释，这是第一条；要不要给其它列也补，不在本票。
  理由：那些注释没有已知的语义偏移，为了整齐去补会造出一批"改文案就红"的脆弱断言。

## 验收

- 上表第一行按"先红的样子"红过一次。
- `./mvnw -o clean verify` 全绿（`PersistenceSchemaTest` 走 Testcontainers，会真跑 V9）；
  `scripts/check-ticket-cases.sh` 通过。
