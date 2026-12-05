# 票 01 把 14 份迁移合并成 4 份基线

**Status:** resolved
Blocked by: —
裁决来源：无需 ADR——沿用 ADR-0005 的"Flyway 版本化、只有一个入口"与 `CONTRIBUTING.md`
「迁移与种子」的基线口径（2026-11-09 / 11-10 / 11-19 三轮之后第四次），用户当场指名的这一件事。

## 做什么

`claw4j-agent` 的 `V3`..`V16` 收成四份，一个 schema 一份：

| 文件 | 吸收了什么 |
| --- | --- |
| `V3__session.sql` | 原 V3 + 进度卡（V7）+ 事件条件意图（V8） |
| `V4__rag.sql` | 原 V4，不动 |
| `V5__run.sql` | 原 V5 + 来源键与删 `actor_role`（V9）+ 执行决策事实（V10）+ 终态配对（V11）+ 消息审计列与假名密钥（V12）+ 工具调用编号（V13）+ 归属与会话两把键（V14）+ 消息行必填互斥（V15）+ `run_id → execution_id`（V16） |
| `V6__channel.sql` | 原 V6，不动 |

重写的时候只做两件事：把补丁叠成最终形状；把注释改成现在时（不再有"V14 加了两列"、"历史行先归一"、
"改名之前"这类叙述）。设计一条没动。

## TDD 用例清单

| 判什么 | 用例名 | 先红的样子 | 结果 |
| --- | --- | --- | --- |
| 历史里只有六份基线 | `BuildContractTest#migrationsFromEveryModuleLandInOneHistory` | 旧文件还在时断言 1..6 红在"实际有 1..16" | ✅ |
| 合并后的形状没漏东西：五张表、审计的约束与索引都在 | `PersistenceSchemaTest#migrationLeavesOnlyTheTablesThatSurvived` | 漏一张表或少一条约束即红 | ✅ |
| 执行编号仍必填（约束名没在合并里丢） | `PersistenceSchemaTest#anAuditEventWithoutAnExecutionIdDoesNotLand` | 少了 `ck_audit_event_execution_required` 时红在"插得进去" | ✅ |

## 复核

复核：2026-11-23 `./scripts/verify.sh` 全绿（失败 0 / 错误 0 / 跳过 0）。**跑过反例**：塞一份
`V7__probe.sql`（`select 1`），`migrationsFromEveryModuleLandInOneHistory` 红在
「but some elements were not expected」（多出 7）；删掉后绿——**注意要连着删
`claw4j-agent/target/classes/db/migration/V7__probe.sql`**，Maven 不会删掉旧资源，不删会继续红。
**形状比对**：整理前的库（`claw4j_squash`）与整理后的库（`claw4j_squash2`）各查一次
`information_schema` / `pg_constraint` / `pg_indexes` / `pg_description`，差异只有本轮有意改写的
注释；比对中发现并补回两处漏写（`ck_audit_event_actor_present`、
`ck_audit_event_channel_message_only`），补完后四类对象逐项一致。

## 缺口

- **旧库要重建**：本地已有的 `claw4j` 库记着 V3..V16 的账，而 V7..V16 的脚本已经不在了，
  Flyway 会报 applied-but-not-resolved。drop 之后重启一次即可（`CONTRIBUTING.md` 已写）。
- **两份比对用的库留在本地**（`claw4j_squash` 整理前 / `claw4j_squash2` 整理后），要复跑比对时
  直接查它们；清掉要人来点。

## 补充（2026-12-05）：再合并成全库一份基线

用户当场指名「把所有的表，按最新的版本合并，保留最新的信息，旧的信息和解释的信息全部去除」。
四份基线加上之后长出来的补丁（toolaccess 的 V7/V8、governance 与 run 侧的 V9..V12、示例 sales 的
两份）再收一次，落到 `claw4j-agent/src/main/resources/db/migration/` 的两个文件：

| 文件 | 内容 |
| --- | --- |
| `V1__schema.sql` | 六个 schema 的全部 DDL，历史 ALTER 折进建表，65 条 `COMMENT ON` 保留 |
| `V2__seed.sql` | 示例业务的种子（原来的 `V1__sales.sql` / `V2__pin_seed_dates.sql`） |

只做两件事：补丁叠成最终形状；注释改成现在时，文件头不再有"由哪几份合并"以外的版本史。
设计一条没动。留痕在 `docs/adr/0001-rebuild-on-spring-ai-2-0-1.md` 的「修订（2026-12-05 晚些时候）」。

**与上一轮不同的两处判据**：

- `BuildContractTest#migrationsFromEveryModuleLandInOneHistory` 断言从 1..6 改成正数第 1、2 版——
  版本号不再一个 schema 一个。
- `ToolIndexSchemaTest` 重写：`claw4j_tool` 的两张表不再是两份迁移各建一张，改由一份基线建。

**先验后改**：空库跑新旧两套各一次，比 `information_schema` / `pg_constraint` / `pg_indexes` /
`pg_description`，差异 0。整理后演示库（`claw4j_demo`）与本地默认库（`claw4j`）各自重建，
两库在六个 schema 里都是表 17 / 列 174 / 约束 62 / 索引 47 / 列注释 50（运行时才建的
`vector_store` 与 `tool_index` 不算在内），与整理前的演示库逐项一致。

