# 票 01：把审批在 local 上打开——一个写工具当靶子，两个审批人，exec 改成 ask

**Status:** resolved

**裁决来源：** ADR-0052（演示部署默认打开审批：一个写工具当靶子，两个审批人）。

## 事实

| 项 | 现状 | 出处 |
| --- | --- | --- |
| `application.yml` `tools.exec.mode` | `full`（不判白名单、不问人） | `claw4j-app/src/main/resources/application.yml:453` |
| `application.yml` `approval.required-tools` | 空 | 同上 `:367` |
| `application.yml` `approval.approvers` | 空（启动打一条 WARN） | 同上 `:364` |
| `application-local.yml.example` `approvers` | `[]` | `:45` |
| 本地 `application-local.yml`（不入库） | `approvers: [ethan, ou_…]`，无 `required-tools`、无 exec 覆盖 | 工作区文件 |
| 审批表 | `claw4j_run.approval_request`，`pending → allowed/denied/expired`，兑现标记 `consumed_at` | `JdbcApprovals` |
| 已有机制用例 | `claw4j-app` `ApprovalFlowTest` 13 条（真库 + 假模型 + 假工具 `sendEmail`） | `claw4j-app/src/test/.../ApprovalFlowTest.java` |
| 已有手工验收 | `README-testing-capabilities.md` C2（exec 三档，要改两个参数）、C3（资格与过期，2026-11-28 实测四条）、C4（`required-tools=TodoWrite`，要换实例） | 同文件 `:354`、`:409`、`:421` |
| 业务写工具 | **一个都没有**：`querySales` 是只读（SQL 校验 + 只读事务） | `claw4j-example-sales` |

所以"功能没验过"这句话只对一半：机制在 `ApprovalFlowTest` 与 C2/C3/C4 里验过；**没验的是"起一份
local，不改任何参数就能撞见审批"**——这正是本票要补的。

## 步骤

1. 新增 `examples/mcp/approval_mcp_server.py`（用现成的 `mcp_stdio.py` 骨架）：
   - `approval_refund(orderId, amount, reason?)`：写，追加一行到 `<tmp>/claw4j-approval-demo/refunds.jsonl`
   - `approval_export(rows=1000, format="csv")`：批量，写一份 CSV，回"导出了几行、落在哪"
   - `approval_peek(orderId)`：只读，**不进名单**，做对照
2. `application-local.yml.example`（入库）加：`capability.mcp.servers.approval`、
   `approval.required-tools: [approval_refund, approval_export]`、`approval.approvers: [ethan, approver-1]`、
   `tools.exec.mode: ask`。本地那份（不入库）同步，用来跑验收。
3. `README-testing-capabilities.md`：
   - C4 改成用 `approval_refund` / `approval_export`，**不用换实例**；`TodoWrite` 那条降为"另一种写法"
   - C2 的"要换实例"改成"`local` 已是 `ask`，不用换"；三档覆盖仍按命令行验
   - 末尾那张"手工验收怎么复核"的表同步 C4 的判据
4. `README-QA.md` 的「默认哪些动作要人批？」按新配置改写：演示部署带一个例子，框架默认仍空/full。
5. `docs/agents/guardrails.md` 的缺口行（"exec 默认不批（mode=full）"）补上"`local` 已改 `ask`"。
6. 起 local 实例跑端到端（见下）。

## 判据（这一票不是"用例绿"，是"起完就能撞见"）

| 判什么 | 怎么判 | 先红的样子 |
| --- | --- | --- |
| 写工具被拦 | 问一句"给 A-1001 退 99 元"。`approval_request` 多一行 `pending`、`tool_name=approval_refund` | 工具直接执行了、`refunds.jsonl` 多一行 |
| 换个人能批 | `POST /api/approvals/{id}` 带 `X-Claw4j-User: approver-1` → `granted` | `403 not_approver`（名单没填 `approver-1`） |
| 批了才执行 | 新一轮里工具真的跑了：`refunds.jsonl` 多一行、审计 `succeeded` 带 `approval_id` | 一直停在 pending，或执行了两次 |
| 只读不拦 | 问一句"查一下 A-1001 的退款状态"（`approval_peek`）→ **不产生** `approval_request` 行 | 也弹一张卡（名单写错成 `approval_peek`） |
| 批量一张卡 | 问"导出 500 行"→ 一张卡、批一次就导出 500 行 | 按行数弹多张卡（没有这个机制，但要知道"没有"） |
| 命令也要点 | 问"跑一下 hostname"→ 一张卡（`exec.mode=ask`） | 直接执行（说明 `ask` 没生效） |

## TDD 用例清单

| 判什么行为 | 用例名 | 先红的样子 | 结果 |
| --- | --- | --- | --- |
| 退款真的写进文件（回话不算数） | `examples/mcp/test_servers.py`（`python3 -m unittest test_servers.ApprovalServerTest`）`ApprovalServerTest.test_refund_writes_exactly_one_line` | 回了"已退款"，`refunds.jsonl` 里没有 | ✅ |
| 被拒的调用不留半条记录 | `ApprovalServerTest.test_refund_refuses_bad_amount_without_writing` | 先写一行再抛（顺序写反就是这样） | ✅ |
| 批量导出就是一次调用 | `ApprovalServerTest.test_export_writes_requested_rows` | 行数不是 1 + rows | ✅ |
| 只读的 `peek` 不写文件 | `ApprovalServerTest.test_peek_is_read_only` | `peek` 顺手落盘，或读数不涨 | ✅ |
| 名单与脚本对得上、exec 不回 full | `claw4j-app` `BuildContractTest#localProfileKeepsApprovalVisible` | 把 example 里的 `mode: ask` 改回 `full` → 红（**已变异验证**：`expected: "ask" but was: "full"`） | ✅ |
| 拦 → 批 → 执行这一整条 | 手工（见"结果"表） | 批了不执行 / 执行两次 / 审计没有 `approval_id` | ✅ |

**复核：2026-12-01 `./scripts/verify.sh`**（9 个模块全绿，失败 0 / 错误 0 / 跳过 0）+ 本地 `local` 端到端（见"结果"）。

## 验收

- `./scripts/verify.sh` 全绿（失败 0 / 错误 0 / 跳过 0）。
- 上面六条判据在 `local` 上逐条走通，证据路径记在"结果"一节（JSONL 路径、审批编号、审计行）。
- `application-local.yml.example` 与本地那份**键一致**（值可以不同：本地有真实 key）。

## 结果（2026-12-01 08:06–08:12，`local`，未加任何命令行覆盖）

| 判据 | 实测 | 证据 |
| --- | --- | --- |
| 写工具被拦 | `approval_refund` 一行 `pending`，`refunds.jsonl` 保持 1 行 | id `d9ac34f9-669a-4896-960a-d452b992f94b` |
| 换个人能批 | `approver-1` 点 → `granted`「这件事已经接着往下做了」 | `status=allowed`、`decision=allow-once`、`consumed_at` 非空 |
| 批了才执行 | `refunds.jsonl` 2 行，新行带子进程 `pid=91815` | 审计 `tool.action.finished` `succeeded` 带 `approval_id` |
| 只读不拦 | `approval_peek` 直接答"1 条记录"，**没产生**审批行 | 同一时刻库里只有 refund 那条 |
| 批量一张卡 | `{"rows":500}` 一张卡，批一次生成 501 行 CSV（表头 + 500） | `export-20261201-081111.csv` |
| 命令也要点 | `Bash` 一行 `pending`（`frozen_plan.cwd` + command），批后执行 | id `4ac07f27-…`，审计 `succeeded` 带编号 |

**两个坑**（都当场踩了）：

1. **YAML 里 list 中间夹注释**：`- approver-1` 写成 4 空格后缩进、且前面插了一行注释，启动直接
   `while parsing a block mapping`。改完用 `ruby -ryaml -e 'YAML.load_file(...)'` 校验两份配置，
   比等 Spring 报错快。
2. **单模块打包解不动兄弟模块**：`-pl claw4j-app package -o` 报 `claw4j-rag ... has not been downloaded`
   ——要 `-am`，或者直接全量 `package`。这次只是改了 resources，全量约两分钟。

**留在磁盘上的验收材料**（用户要自己复跑，别删）：

- `/var/folders/…/T/claw4j-approval-demo/refunds.jsonl`（2 行）
- `…/export-20261201-080606.csv`（手工调 server 的 5 行）与 `…/export-20261201-081111.csv`（500 行）
- `claw4j_run.approval_request` 里四条行（两条 allowed、两条 Bash pending，未清）
