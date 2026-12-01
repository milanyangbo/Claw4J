# 票 01：抽出 `claw4j-governance`（审计 + 审批）

**裁决**：ADR-0057（`docs/adr/0057-extract-governance-module.md`）
**Status:** resolved

## 要做的事

1. 新建模块 `claw4j-governance`，两个子包 `audit` / `approval`，把 agent 里那 29 个类搬进去。
2. 解掉三处反向依赖：`PiiRedactor` → `core.text`、`scopeOf/toolCallIdOf` → `governance.audit.ToolCallScopes`、
   `CRON_PREFIX` → `core.domain.SessionKeyFormat`。
3. 迁移不搬（V5 已执行过），测试通过 `claw4j.migrations.dir` 读真实迁移文件。
4. 给这两块补自己的真库用例，把覆盖率抬过 60% 的分模块闸。
5. `scripts/verify.sh` 的模块清单加一项。

## TDD 用例清单

覆盖率这件事在本票是硬约束，所以清单分两层写：前半是**规则**（不起容器，判行为），
后半是**SQL 语义**（真库，判「那行 where 改坏了会不会红」）。

| 判什么 | 用例 | 状态 |
| --- | --- | --- |
| 登记一条：编号回得来、行是 pending、摘要脱敏后才落库 | `JdbcApprovalsTest#askWritesAPendingRow` | ✅ |
| 缺发起人 / 工具名 / 指纹：一条都不写 | `JdbcApprovalsTest#askRejectsIncompleteRequests` | ✅ |
| 批准一次：结论落库并当场消费，照着冻结件真跑，再叫醒那段对话 | `JdbcApprovalsTest#allowOnceRunsTheFrozenPlanAndWakesTheConversation` | ✅ |
| 拒绝：理由落库，原对话收到那条理由 | `JdbcApprovalsTest#denyStoresTheReasonAndTellsTheConversation` | ✅ |
| 以后都放行：命令段进放行表，长期通行证不写兑现时间 | `JdbcApprovalsTest#allowAlwaysRemembersTheSegments` | ✅ |
| 资格不够：不在名单、自己的请求，都落不下来，行仍挂着 | `JdbcApprovalsTest#onlyListedPeopleCanApprove` | ✅ |
| 没有这个编号 / 没给编号：不编结论 | `JdbcApprovalsTest#unknownIdsAreReportedAsSuch` | ✅ |
| 点得太晚：落成 expired/timeout，不补批准 | `JdbcApprovalsTest#tooLateIsExpiredNotGranted` | ✅ |
| 清扫只收已经到点的那几条 | `JdbcApprovalsTest#expireDueSweepsOnlyWhatIsDue` | ✅ |
| 子代理那一轮的拒绝不投回去 | `JdbcApprovalsTest#subagentRejectionsAreNotDelivered` | ✅ |
| 部署里没有 Agent：结论落得下来，但说清没人可告知 | `JdbcApprovalsTest#withoutAnAgentTheConclusionIsStillStored` | ✅ |
| 没有冻结件却选「以后都放行」：什么都不改 | `JdbcApprovalsTest#allowAlwaysNeedsSomethingToRemember` | ✅ |
| 批准之后执行失败：结论已用掉，叫醒文案说清没成 | `JdbcApprovalsTest#failedExecutionIsReportedNotSwallowed` | ✅ |
| 空表回空页、不给游标 | `JdbcAuditQueryTest#emptyTableIsAnEmptyPage` | ✅ |
| 新的在前、类型各是各的、工具行没有消息列 | `JdbcAuditQueryTest#rowsComeBackNewestFirst` | ✅ |
| 按执行编号过滤不混入别人 | `JdbcAuditQueryTest#filterByExecution` | ✅ |
| 按 kind + status 过滤 | `JdbcAuditQueryTest#filterByKindAndStatus` | ✅ |
| 翻页用 seq 游标：不重不漏，最后一页没游标 | `JdbcAuditQueryTest#pagingUsesTheSeqCursor` | ✅ |
| 消息行带自己的列、按通道能查、身份是假名 | `JdbcAuditQueryTest#messageRowsCarryTheirOwnColumns` | ✅ |
| 时间窗是闭区间，换算在库里做 | `JdbcAuditQueryTest#timeWindowIsInclusive` | ✅ |
| 不给过滤条件：走默认条数 | `JdbcAuditQueryTest#nullFilterFallsBackToTheDefault` | ✅ |
| 交接一次性：取走即删 | `JdbcDecisionFactsTest#takeIsOneShot` | ✅ |
| 三格任意一格对不上就取不到 | `JdbcDecisionFactsTest#nothingIsTakenWhenAnyKeyDiffers` | ✅ |
| 缺任何一格不写也不取 | `JdbcDecisionFactsTest#blankKeysAreIgnored` | ✅ |
| 按年龄清，只清过期的 | `JdbcDecisionFactsTest#pruneRemovesOnlyWhatIsOld` | ✅ |
| 定时清那一档用一小时 | `JdbcDecisionFactsTest#pruneStaleUsesAnHour` | ✅ |
| 两把会话键都在时各归各位 | `AuditScopesAndOutcomesTest#bothSessionKeysAreUsed` | ✅ |
| 子链只塞了 CONVERSATION_ID：会话键退回它 | `AuditScopesAndOutcomesTest#sessionKeyFallsBackToTheConversationId` | ✅ |
| 没有工具上下文：空作用域，不抛 | `AuditScopesAndOutcomesTest#missingContextIsAnEmptyScope` | ✅ |
| 调用编号空白与缺失都算没有 | `AuditScopesAndOutcomesTest#toolCallIdStaysNullWhenUnknown` | ✅ |
| 超时最具体：包在 IO 里也算超时 | `AuditScopesAndOutcomesTest#timeoutWinsOverCancellation` | ✅ |
| 中断与 IO 按取消记、其余按失败记 | `AuditScopesAndOutcomesTest#cancellationAndFailureAreToldApart` | ✅ |

搬过来但**行为没改**的那几份继续跑（`ToolCallAuditTest`、`AuditLedgerTest`、`MessageAuditTest`、`VisibleTest`），
它们原本就在验规则，跟模块位置无关。

## 缺口

- `ApprovalRequiredToolCallback`（56 行）与 `AgentExecApprovalPort`（37 行）没有本模块的用例：
  前者要一条真的工具回调链，后者要 exec 端口与 `ExecCallContext`。它们仍只被 agent 的整机测试间接覆盖。
- `ElevatedCommand`（27）、`CatalogPlanRunner`（25）、`Elevations`（24）同样留在 0 覆盖——
  这一票只补到 60% 之上，不追求全覆盖；下一张开在「治理模块补齐非 SQL 部分」。
- 真库用例要求本机有 Docker。没有 Docker 时这 32 条会报错，红与代码无关（ADR-0057 代价一）。
- **`scripts/verify.sh` 最后一行仍然红**，原因与本票无关：`claw4j-core` 的 `ExecToolTest` 有 27 个
  `@Test`（上限 26），在本票之前就超了，本票一行没碰它。构建本身全绿（失败 0 / 错误 0 / 跳过 0）。

## 复核

复核：2026-12-01 `./scripts/verify.sh` —— `./mvnw -o clean verify` 全绿（13 个模块 BUILD SUCCESS，
失败 0 / 错误 0 / 跳过 0）；`claw4j-governance` 9 个测试文件、单文件最多 13 个方法、
行覆盖率 69.2%（719/1039），58 条用例全过。脚本自身的红只剩 core 那条既有超限（见缺口）。
