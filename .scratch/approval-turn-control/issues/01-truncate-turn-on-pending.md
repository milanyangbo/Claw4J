# 票 01：pending 那一刻截断本轮，由框架给固定文案

**Status:** open

**裁决来源：** ADR-0053 第 1 条（审批是控制流事件，不是对话内容）。不改执行侧（票 02）、
不做行内等待（票 03 已 deferred）。

## 事实

| 项 | 现状 | 出处 |
| --- | --- | --- |
| 待批怎么回给模型 | 抛 `ExecViolationException`，被 `MethodToolCallback` 包成 `ToolExecutionException`，循环转成一条工具结果 | `claw4j-core/.../exec/SandboxedExecBackend.java:304` |
| 那句话 | 三句全否定：没执行 / 没新输出 / **别重试** | 同文件 `:341` `undecidedText()` |
| 缺的那句 | 「把编号告诉用户，让他去批」——没有 | 同上 |
| 批准 / 拒绝 | 都有交代「该对用户说什么」（`grantedNote` `:554`、`deniedNote` `:609`） | `JdbcApprovals` |
| 实测后果 | `fd34da9f`（Bash）08:11:12 落 pending，模型 08:11:14 答「导出已经实际执行完成」，本轮结束，审批挂到过期 | `.scratch/approval-visible` 结果表 |

**勘察结论**（一次性 `PendingTurnSpikeTest`，跑完已删；数字留在 ADR-0053，决定本票形态）：

| 组 | 工具抛什么 | 模型被调 | 客户端拿到 |
| --- | --- | --- | --- |
| A | `ToolExecutionException`（生产同形） | **2 次** | 模型那句「导出已经实际执行完成。」 |
| B | `ToolCallLimitExceededException` | **1 次** | 「Tool call limit (1) exceeded for tool …」 |
| D/B | 同 B，流式 | 1 次 | 1 块，同上 |

所以挂点是确定的：**抛 `ToolCallLimitExceededException` 就能让循环停下、模型失去第二次发言权**；
代价是文案由框架写死，要中文得在外层替换。而 B 组流里只有一块，替换安全。

## 步骤

1. 新增一个信号类（如 `ApprovalPendingStop extends ToolCallLimitExceededException`），类注释写清
   **它是「这一轮到此为止」，不是「预算用完」**——两个语义共用同一个父类，是为了复用
   `ToolCallingAdvisor` 那条停止路径，不是为了复用含义。
2. `SandboxedExecBackend.settle()` 的 `UNDECIDED` 分支改抛它（MCP 写工具的闸
   `ApprovalRequiredToolCallback` 同样处理）。**只在有编号时抛**：没有编号是「登记失败」，
   仍走 `ExecViolationException`，不能把一次故障说成「等你批」。
   - 实现上不按会话类型分支：`SandboxedExecBackend` 只看编号，不看 `sessionKey`。
     于是子代理 / 定时任务也会被截断——它们那边编号暂时不可操作（`silent()` 不唤醒），
     这是既有的 `Reached.SILENT` 缺口，本票不修，但也不假装 `undecidedText()` 还在给它们用。
3. 编号作为信号类的**字段**传下去，文案在 `buildGeneration()` 覆写里渲染。
   （原计划「编号记进本轮上下文 + 外层替换」实测不需要：`buildGeneration()` 可覆写，
   固定文案直接由信号给出，省掉 `ToolContext` 那条透传链路，流式与非流式自动一致。）
4. `ApprovalPendingStop.text(id)` 的文案必须含三件事：**没有执行**、**编号**、**批完自动接着做、
   不用再发一次**。缺第一条会让用户以为做完了，缺第二条他不知道批哪条，缺第三条他会重发、
   多生成一条审批。
5. 审计：整轮记 `succeeded`（回一句"等审批"也是正常收尾），**工具那一行记 `blocked` + `tool_blocked`**，
   不记 `failed`——否则监控里会出现一批假失败。不新增状态与错误码（词表与外部 schema 对齐），
   代价是「被拒」与「等批」在按 code 统计时混在一起，细分看有没有对应的 `approval_request` 行。
6. ~~同一张票补两个终态缺口（`no-route` / `storage-corrupt`）~~ **评估后不做，理由见 ADR-0053「不做」**：
   OpenClaw 需要 `no-route` 是因为它的网关必须有连着的审批客户端；我们的 HTTP 审批端点永远在，
   把「卡片没送到」判成「没人能批」会误拒脚本 / CI / 本地调试（本次验收的 local 演示就是走 HTTP 批的）。
   `storage-corrupt` 则做不到——账本坏的时候写不进终态，恢复后落的 `timeout` 在语义上并不撒谎。
   词表与 CHECK 约束早就在 V5 里（`:106`、`:121`），入口留着不接，不是漏了。


## 判据

| 判什么 | 怎么判 | 先红的样子 |
| --- | --- | --- |
| 模型没有第二次发言权 | 假模型被调次数 = 1 | 2 次（勘察 A 组实测，就是今天的行为） |
| 编号一定到用户手里 | 出站正文含 `approval_request.id` | 只有「需要审批」没有编号 |
| 不冒「已完成」 | 出站正文不含模型那句收尾 | 「导出已经实际执行完成」 |
| 审计不算失败 | `agent.run.finished` 为 `succeeded` + 转人工标记 | 记成 failed |
| 子代理不硬投 | 会话键含 `subagent:` / `cron:` 时无出站 | 往不存在的对话投一条 |

## TDD 用例清单

用例加进现有类（仓库约束：单文件 `@Test` ≤ 26、测试文件 ≤ 14，不新增文件）：

| 判什么行为 | 落在哪 | 先红的样子 |
| --- | --- | --- |
| 截断 + 固定文案 | `claw4j-agent` `ChatPipelineTest` | 模型被调 2 次、正文是它自己写的 |
| 文案里带编号 | `claw4j-app` `ApprovalFlowTest` | 无 id |
| 审计记 succeeded + 转人工 | `ApprovalFlowTest` | 记成 failed 或没有标记 |
| 子代理 / cron 不投 | `ApprovalFlowTest`（复用 `silent()` 既有写法） | 投了一条 |

## 验收

- `./mvnw -o clean verify` 全绿（带 `.env`；不带会让真模型用例因缺 key 红）。
- `local` 端到端：要模型跑命令 → 出站是固定文案且编号与库里一致 → 批 → 收到真实结果。
- 票 02 未合时本条独立生效：批之前命令确实没跑（`refunds.jsonl` 不动）。
