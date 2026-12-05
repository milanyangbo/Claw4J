# ADR-0057：审计与审批独立成模块 `claw4j-governance`

**日期**：2026-12-01
**状态**：accepted

## 背景

`claw4j-agent` 里还有两块与编排无关的东西：

- `io.github.claw4j.agent.audit`（15 个类、2129 行）：这一轮发生过什么，以什么形状留成流水。
- `io.github.claw4j.agent.approval`（14 个类、2115 行）：这次调用要不要先问人，人点了之后怎么落。

它们与 `turn` / `session` / `memory` 的差别在于**变化的原因不是「对话怎么跑」**：审计改的是「记什么事实」，
审批改的是「谁批的、批完怎么办」。三块加起来（含 observability 的 3479 行）是三个互不相干的问题，
正是 ADR-0010 判据三说的那种「两个变化原因都过千行」。

`claw4j-agent` 现在是 12 个模块里最大的一块，这两块切走之后它剩下的都是编排本身。

## 可选方案

1. **拆成两个模块**（`claw4j-audit` + `claw4j-approval`）：边界最细，但审批与审计本来就是一条链——
   被拦下的调用要写 `blocked` 事件，批准之后执行的调用要在审计里带上 `approval_id`，两边的编号必须对得上。
   拆成两个模块后这条链变成两个模块之间的隐式契约，而且审批要反向依赖审计。
2. **一个模块装两块**：`approval → audit` 是包内引用，那条链仍在同一个 jar 里，方向只有一个。
3. **不拆，按 ADR-0056 的退场条件收手**：包级边界 + ArchUnit 规则。

## 裁决

选 2：新建 `claw4j-governance`，`audit` 与 `approval` 两个子包，29 个类、4334 行，只依赖 `claw4j-core`。

**顺带解掉三处反向依赖**（不先解就是环）：

1. `PiiRedactor` 从 `agent.advisor` 下沉到 `core.text`。它是纯 JDK 正则工具，审批要在落库前脱敏摘要，
   而脱敏规则与「哪些字符看得见」本来就是 core 的事。
2. `MeteredToolCallback.scopeOf/toolCallIdOf` 挪成 `governance.audit.ToolCallScopes`。这两件事是
   「从工具上下文读作用域」，读它的一方不止计量层——审批闸拦下调用时也要写同一份作用域。
   留在 agent，审批就只能反向依赖 agent。
3. `SessionKeys.CRON_PREFIX` 提到 `core.domain.SessionKeyFormat`。审批只用这一个常量判「这一段是不是
   定时任务，拒绝要不要投回去」；为它拖一个 agent 的类进来，等于让治理层认识会话管理。

**迁移不跟着搬**：`V5__run.sql` 里的六张表（`approval_request`、`agent_schedule`、`audit_event`、
`execution_decision_fact`、`exec_allowlist`、`audit_identity_key`）早已执行过，Flyway 的 checksum 钉在那里。
拆一份出来等于让已部署的库在下次启动时判定「迁移被改过」。所以六个表仍归 agent 的那份迁移，
新模块一行 DDL 都没有——这不是遗漏，是「已经发生过的历史不能重写」。

> **修订（2026-12-05）**：全库迁移合并成 `claw4j-agent` 的 `V1__schema.sql` 之后，这条的**前提**变了
> ——六张表的 DDL 现在在那份基线里，不是"仍归 agent 的那份迁移"。结论不变：治理模块依旧一行 DDL
> 都没有；但"理由"不再是"已执行过的历史不能重写"（那一轮正是一次有意的重写，见 ADR-0001 的修订）。

**测试用真库（testcontainers）**，这是本 ADR 与 0055/0056 最大的不同，原因写在代价里。
测试通过 surefire 的 `claw4j.migrations.dir` 指向 agent 的**真实迁移文件**，不复制一份：
复制会让「测试用的是旧 DDL」静默很久，而这两块被测的东西有一半就是那几行 SQL 的语义
（「只在还挂着且没过期的那一行上落得下来」「按 seq 而不是按时间翻页」「取走即删」）。

## 代价

- **构建开始依赖 Docker**。本仓此前的 Docker 依赖只出现在 `claw4j-app` 的几条集成测试上；现在
  `claw4j-governance` 自己的回归也要它。没有 Docker 的机器上，这两块的红与代码无关。
  这条与 ADR-0056 记的退场条件正面冲突——它的原话是「把集成测试拆碎才能满足分模块闸，说明这条边界
  把测试结构带坏了」。裁决是**接受，但不拆碎**：不把 `ObservabilityTest` 那种整机测试搬进来，
  而是给这两块**写自己的、只依赖一张表的真库用例**。
- **覆盖率要靠新用例撑**。刚搬完是 15.1%（158/1039），补齐后 69.2%（719/1039），中间那 563 行
  全部来自 `JdbcApprovalsTest`（13 条）、`JdbcAuditQueryTest`（8 条）、`JdbcDecisionFactsTest`（5 条）、
  `AuditScopesAndOutcomesTest`（6 条）。`ApprovalRequiredToolCallback`（56 行）与
  `AgentExecApprovalPort`（37 行）仍在 agent 的整机测试覆盖之外——它们要么需要真实工具回调链，
  要么需要 exec 端口，本票没有补。
- **`agent` 少了两块**：测试文件从 20 降到 18，覆盖率随之变化（见票面复核数字）。
- 模块数 12 → 13。

## 退场条件

- 真库用例的启动时间成为构建的主要成本（现在 4 个类各起一个容器，合计约 14 秒）时，
  把容器收成共享单例；**但数据仍必须每条用例自己清**，共享容器最容易出的错是「上一条的残留让这条绿」。
- 如果哪天审批要独立部署（只装审批、不装对话），把它从本模块再切出去——那时
  `approval → audit` 这条链要变成显式的端口，不再是包内引用。
