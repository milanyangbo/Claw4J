# 03: persistence 开着但表不在 → 启动失败

**What to build:** `claw4j.persistence.enabled=true`（默认）而 `claw4j_run` 下那几张表查不到时，
进程起不来，消息里点名缺哪张表与两条补救路（打开 flyway / 先跑迁移）。现在是启动不探、
第一条 SQL 才炸，而那条 SQL 可能出现在第一次审批、第一次审计，甚至第一轮问答。

**裁决：** [ADR-0066](../../../docs/adr/0066-config-fail-fast-and-usable-defaults.md)

**Blocked by:** —

**Status:** resolved

## 做什么

1. **新建 `SchemaPresence`**（`claw4j-agent`，与 `AgentPersistenceConfiguration` 同包）：
   - 一个纯静态方法 `missing(Set<String> present, List<String> required)` 返回缺的表名——纯函数，
     不碰库，单测直接喂集合；
   - 一个 `InitializingBean`，`persistence.enabled=true` 时用 `select to_regclass(?)` 逐张探，
     缺任何一张就抛 `IllegalStateException`，消息里列出缺的表、当前 `spring.flyway.enabled` 的值、
     以及「要么打开 flyway（`spring.flyway.enabled=true`），要么先跑迁移」。
   - 必需表清单：`claw4j_run.audit_event`、`claw4j_run.approval_request`、`claw4j_run.agent_schedule`、
     `claw4j_run.agent_usage_window`、`claw4j_run.prompt_archive`。
2. **`application.yml` 第一行那句「不装数据库也能启动」要改**：现在它靠 Hikari 懒连接撑着。
   加探表之后，默认配置没有库就起不来；要保住无库启动，必须显式
   `claw4j.persistence.enabled=false`（那时审计、审批、定时任务一起退化）。
   同一句要同步到 `README.md`。
3. **`CONTRIBUTING.md` 的「数据库」一节**：把「不起库也能跑」的说法改成「关掉 persistence 才是不起库」。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 缺表时把缺的名字全列出来（不是只报第一张） | `SchemaPresenceTest#listsEveryMissingTable` | 现在没有这个方法 | ✅ |
| 表齐了返回空 | `SchemaPresenceTest#passesWhenNothingIsMissing` | 同上 | ✅ |
| 一张都没查到时，必需清单原样返回 | `SchemaPresenceTest#reportsEverythingWhenTheSchemaIsEmpty` | 同上 | ✅ |

复核：2026-12-02 `-Dtest=SchemaPresenceTest` 3/3 绿（实现前 3/3 红）。

复核：待跑

## 缺口

- **探表只看「在不在」，不看「列对不对」**：库是旧版本、表在但缺列时，仍然要等第一条 SQL 才炸。
  要验列得用 `information_schema.columns` 比对一份清单，那是第二张票的事。
- **容器冷启动 + 外部迁移流水线上可能假失败**：ADR-0066 的退场条件写了改法（等一次再判），本票不做。
- **实机没验过「缺表」**：要在真实例上造一个空库，跑起来看报错。归验收，不归单测。
