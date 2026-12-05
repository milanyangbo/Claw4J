# 0053 审批之后的交接：谁执行、谁说话

- Status: accepted
- Date: 2026-12-01（票 01、票 02 当天落地）
- 裁决：审批一旦落到"待批"，**这一轮就到此为止**——不再让模型为它组织措辞，也不让它重发同参数来兑现。
  两件事分别交给框架：**pending 时截断本轮给固定文案**（票 01），**批准后由框架执行再把真实结果叫醒模型**（票 02）。
  行内等待（同步阻塞）**不做**，理由见"不做"一节。

## 背景

### 现状：待批这件事现在交给模型收尾

`SandboxedExecBackend` 在待批分支抛 `ExecViolationException`（`claw4j-core/.../exec/SandboxedExecBackend.java:304`），
交给模型的那句话是 `undecidedText()`（`:341`）：没执行、没新输出、**别重试**——三句全是否定，
没有一句"把编号告诉用户"。而同一套机制里批准（`grantedNote` `:554`）与拒绝（`deniedNote` `:609`）
都交代了该对用户说什么。

2026-12-01 的实测（`.scratch/approval-visible`）证明后果：`fd34da9f`（`Bash`）08:11:12 落 pending，
模型 08:11:14 直接答"导出已经实际执行完成"，本轮结束，审批挂到过期。**用户以为已经干完了。**

### 勘察：为什么会这样，怎么才能停下

一次性勘察（`PendingTurnSpikeTest`，跑完已删；数字保留在此，便于复核）：

| 组 | 工具抛什么 | 模型被调 | 客户端拿到的文本 |
| --- | --- | --- | --- |
| A | `ToolExecutionException`（生产同形：`MethodToolCallback` 对 `ExecViolationException` 的包装） | **2 次** | 模型那句"导出已经实际执行完成。" |
| B | `ToolCallLimitExceededException` | **1 次** | `Tool call limit (1) exceeded for tool 'approval_refund'` |
| C | 裸 `RuntimeException`（绕开 `MethodToolCallback`） | 1 次 | 异常逸出到调用方 |
| D/A | 同 A，流式 | 2 次 | 发 1 块：模型那句（**已发出，撤不回**） |
| D/B | 同 B，流式 | 1 次 | 发 1 块：框架那句 |

三条结论：

1. 问题不在模型——是**我们的异常被框架当成"可继续"的信号**：`MethodToolCallback` 把
   `ExecViolationException` 包成 `ToolExecutionException`，工具循环把它转成一条工具结果，模型于是有第二次机会。
2. **截断不需要发明机制**：抛 `ToolCallLimitExceededException`，`ToolCallingAdvisor` 就停下循环并把
   `buildGeneration()` 的文本作为最终回答交出去。这也实证了 `ToolCallBudget` 注释里那句"超限必须 `THROW`"。
3. **文案是框架写死的英文**，要中文得在外层替换；而 B 组流里**只有一块**，替换是安全的——
   A 组那样"模型已经说了"的情况才撤不回。

### 对照

- OpenClaw：能送达审批时 `wait within the current tool call`（模型压根没有发言窗口）；异步那一支由网关
  自己执行，完成后用固定文案 + `idempotencyKey` 叫醒（`bash-tools.exec-approval-followup.ts`）。
- OpenAI computer-use 官方："**模型的选择或完成消息均不能代替审批**"；未确认检查即终止运行。
- OpenAI Agents SDK / LangGraph：审批是中断，`resume` 同一个 run，不是"新的一轮对话"。

方向一致：**审批是控制流事件，不是对话内容**。

## 裁决

1. **待批即截断本轮。** 待批分支抛一个继承 `ToolCallLimitExceededException` 的信号
   （语义是"这一轮到此为止"，不是"预算用完"）。用户看到的是固定文案：
   「这个动作没有执行，已经登记成一条审批请求（编号 `<id>`）。现在不用重复发起；批准之后才会执行。」
   - 这句话里的两个限定是必须的：**"现在"**——批准之后框架会自己跑，那时不需要它重发，但在批准之前重发
     只会多生成一条 pending；**"批准之后才会执行"**——不写"会自动执行并把结果发回"，是因为票 02
     落地之前那是假的（2026-12-01 实测：批准之后什么都没跑）。这两句在票 02 落地后依然为真。
   - **修订（2026-12-05，票 11/票 08 之后的实跑）**：上面那句已改成
     「已提交审批（编号 `<id>`）。批准之后框架会执行，并把结果发回这段对话；不要再发这条命令。」
     起因是"没有执行"这个**完成态**说法与叫醒文案打架：批准之后叫醒说"已经跑完了"，历史里那句仍说
     "没有执行、批准之后才会执行"，模型按它又发了一遍同一条命令——`recon22` 实测两个 allow-once、
     同一个 `args_digest`、间隔 11 秒、两次都执行（`bash -c 'echo probe-ok'` 跑了两遍）。
     改后两句说的是同一件事（待批时"已提交"、批准后"已执行"），模型没有"那件事还没做"的依据。
     原句保留在这里是为了记住当时的取舍，不是现行口径。
   - 文案由信号类**覆写 `buildGeneration()`** 直接给出，不再需要外层替换（实现时发现的简化：
     省掉编号经 `ToolContext` 透传整条链路，且流式/非流式天然一致）。
   - 审批编号不能靠异常`getMessage()` 透传——它会被 advisor 吞掉；所以编号是信号的字段，文案在覆写里渲染。
   - 审计口径：**工具那一行记 `finished / blocked` + `tool_blocked`，不记 `failed`**；
     整轮仍是 `succeeded`（回一句"等审批"也是一次正常收尾）。不新增状态、不新增错误码——
     词表是与外部 schema 对齐的闭合表，为一个中间态加值要连迁移与配对约束一起动；
     代价是「被拒」与「等批」在按 code 统计时混在一起，要看细分就看有没有对应的 `approval_request` 行。
   - **停止信号必须在反射包装之外拆出来**：`MethodToolCallback` 把 `@Tool` 方法里抛的任何
     `Exception` 包成 `ToolExecutionException`（`:192`），而工具调用管理器接住之后是把它转成
     **一条工具结果**——信号因此失效，用户看到的是框架那句 `Tool call limit (1) exceeded`，
     模型还有第二次发言机会。2026-12-01 实测（`ExecToolTest#pendingSurvivesTheProductionWrapper`
     先红后绿）：拆出的位置在 `ExecContextToolCallback`，它是生产链路里第一处"我们自己的、又在包装外"的代码。
   - 截断**不按会话类型分支**：`SandboxedExecBackend` 只看有没有编号。子代理 / 定时任务同样被截断，
     它们拿到的编号暂时不可操作（`silent()` 不唤醒）——这是既有的 `Reached.SILENT` 缺口，不是本裁决引入的。


2. **批准即执行，`redeem` 退役。** `frozen_plan` 在登记时就落库了，执行端直接用它，不再让模型重发同参数。

   - **「批准」与「用掉」合成一刻**：`decide()` 是一条 SQL 把 `pending → allowed` 与
     `consumed_at / consumed_by` 一起写掉。批准之后不再有「谁去兑」这个环节，就没有「占了但没兑」的中间态。
   - **`redeem` / `REDEEM_SQL` / `Grant` 退役。** 它唯一用途是「模型重发时认出这条已批过」；
     框架直接执行没有重发这个动作，它每次都只可能命中一次，留着就是一段永远走一次的代码，
     还带着一份**为防模型改参数而设**的冻结件逐字符比对——而执行的对象本来就是库里那份冻结件，没有第二个来源。
   - **执行入口走工具回调，但闸不查库**：闸认的是**调用上下文里带的批准编号**
     （`ContextKeys.APPROVAL_ID`），有就放行并写 `audit.granted(...)`，没有才去登记。
     这么做的原因是审批询问点在工具内部（`SandboxedExecBackend` 问 `ExecApprovalPort`），
     绕不过去；既然绕不过去，就让它认编号，而不是让它查一次库。
   - **失败也算用掉**：一次性授权按「尝试」计数，不按「成功」计数（OAuth 授权码、支付收单、
     OpenClaw 的 `consumeAllowOnce` 都是这个取向）。失败只进审计，不改词表——
     `allowed` 只接受 `terminal_reason='user'`（`V5__run.sql:117-119`）。
   - 这一条同时消掉三个已知坑：批准了模型没重发（实测踩过两次）、`grantedNote` 越写越长、执行失败要重批。

3. **拒绝维持现状**：投回主会话，子 Agent / 定时任务不投（`silent()`），已对齐 OpenClaw。

## 不做

- **不加 prompt 约束当边界。** 四家实现都在代码里守，没有一家写在 system prompt 里；上下文一长就会退化，
  而退化后的表现是"用户以为已经干完了"——这是最不该出错的错。
- **不做行内等待（同步阻塞）。** 服务端等一个决定要占一个线程，50 个并发就把池子吃完；
  WorkBuddy / Claude Code 那种"一直挂着"是桌面端长驻进程，服务端复刻不了。
  将来的形态已定：**短轮询起步**（`GET /api/approvals/{id}` 已存在），需要更低延迟再上 `DeferredResult` 长轮询。
- **不引 Agents SDK / LangGraph 那套 checkpoint + resume 状态机。** 我们已有等价物（审批行 + 会话键 +
  发起人快照 + 冻结件），缺的只是"谁执行、谁说话"。
- **不做 `no-route` 终态。** OpenClaw 需要它，是因为它的网关必须有一个连着的审批客户端，
  没有就 headless denial（源码注释原话：*no client connected … expires no-route into the headless denial*）。
  我们的 `POST /api/approvals/{id}` 永远在，`JdbcApprovals` 的卡片字段注释就写着
  「空表示这个部署没有卡片，编号与 HTTP 接口照旧能用」——把「卡片没送到」判成「没人能批」，
  会把脚本、CI、本地调试这一类合法部署全部误拒（本次验收的 local 演示就是走 HTTP 批的）。
  真正会出事的是「标了要人批，却没有任何通知出口，操作者也不知道有审批台」——那是**配置与文案**问题，
  不是一条终态能解决的。
- **不做 `storage-corrupt` 终态。** 它要解决的场景是「账本坏了，别让它看起来像没人批」。
  但账本坏的时候恰恰写不进终态；等库恢复，清扫器落的 `timeout` 并不算撒谎——那段时间确实没有人能批。
  当前行为已经是对的：`redeem()` 读失败 → 按「没有批准」处理（fail-closed）+ `warnOnce` 只打一次日志。
  再补一条几乎不可达的分支，等于用用例养一段死代码。

## 代价

- 待批的那一轮不再由模型组织措辞：如果部署方希望"模型自己解释为什么需要审批"，这一档会让它变得机械。
- 批准后由框架执行，意味着"批准"与"执行"耦合在 `decide()` 这条路径上：执行慢就会拖住审批接口，
  必须异步（返回"已受理"）+ 幂等。
- 审计词表要加一个"转人工"的收尾状态，读写两端都要跟着改。
- **借来的父类是一个隐性契约**：`ApprovalPendingStop` 是 `ToolCallLimitExceededException` 的子类，
  任何"按类型 catch 它"的地方都会把我们这条误判成超限。今天只有 `ChatClientAgentPort.cappedBy()`
  在判这一档，而它看的是 finishReason / 部分工具结果元数据 / 英文原文三者，我们都不命中
  （覆写 `buildGeneration()` 之后 generation 元数据为空）——所以现在是安全的，但这是**靠"恰好没人按类型判"维持的**。
  将来做真正的"中断"原语时应当换掉；在那之前，谁要新增 `catch (ToolCallLimitExceededException)`，
  必须同时想清楚这一档。

## 缺口（不勾进本次验收）

- 执行失败后批准已被用掉的处理（票 02 里定终态与是否允许重批）。
- 批量审批没有行数阈值：批 N 行与批 1 行是同一张卡。
- 子 Agent / 定时任务仍无续跑对话（`Reached.SILENT`）。

## 修订（2026-12-05）：父类换成官方的确认信号，文案改由外层补

Spring AI 2.1 给了真正的"要人确认"原语，所以本 ADR 里"借 `ToolCallLimitExceededException`
当停止信号"那一条（第 1 节与"代价"第 127–131 行）已经还掉：`ApprovalPendingStop` 现在继承
`ToolCallConfirmationRequiredException`。

**换掉之后一处必须跟着换的地方：** 2.1 的暂停分支**不再调用 `buildGeneration()`**——它保留模型
原来的响应，只把"哪几个调用在等"写进元数据 `spring.ai.tool-calls-awaiting-decision`。
于是"文案由信号类自己给出"这个做法不成立了。

现在的做法：编号编进那个 key（`approval:<id>`），`ChatClientAgentPort` 认前缀、取出编号、
把正文换成 `ApprovalPendingStop#text`。非流式走 `cappedText` 的前置判断，流式走 `doOnNext`
里"空正文早退"**之前**的那一段——暂停帧常常没有正文，晚一步判就是一片空白。

**新代价（替代旧代价）：** 这些 key 从此不是纯 tool call id。将来若改用框架的恢复入口
（`ToolCallDecisions.allow(key)` + `executeToolCalls`），它拿这些 key 去匹配模型当时发的调用会对不上。
本仓库的恢复走冻结件（`ApprovedPlanRunner`），不经那条路，所以现在成立；接框架恢复之前，
先把编号从前缀挪到别处。
