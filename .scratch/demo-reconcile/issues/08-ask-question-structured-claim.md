# 票 08：第 6 步让「问」成为推不出的一步（客户主张进结构 + 一句通用约束）

**Status:** resolved

**裁决来源：** 无需 ADR：只改演示素材、一句工具描述与一处配置键，不动任何契约。用户 2026-12-05
当场裁决「以改素材为主，可以适当在代码里加一句通用约束，参考行业的建议」，并授权按
`.scratch/demo-reconcile/issues/` 里真实存在的 01–07 之后开这一张（编号取自目录，不是续号猜的）。

## Problem Statement

票 07 已经把第 6 步降级成「这一版不演问人」，理由是 recon12/13 两轮都自己归因。
2026-12-05 的 recon31（自然提法、`chatId=recon31`、d3）第三次证明同一件事：客户两条主张摆在
开场话术里，它仍然不问——正文直接写「**待确认**」然后继续走，第 2 步 `TodoWrite`、第 4 步
`Write` 也都没发生。

这一轮的工具清单里 `AskUserQuestionTool` / `TodoWrite` / `Write` / `schedule_task` **都在**
（启动日志 `tool.names` 可查），所以不是工具缺失；`SKILL.md` 里也早就写着「拿不准就问」，
所以也不是没提醒过。缺的是两样具体的东西：

1. **客户的主张不在结构里**。它只在开场话术里出现过一次，模型可以把它当成"客户的看法"，
   而不是一条与 `status` 并列、必须交代清楚的字段。真实对账单里异议是有列/有备注的。
2. **没有一条规则说"要写『待确认』就必须先问"**。「可以问」是许可，模型本来就有许可；
   它真正做的是"把这个不确定写进结论、继续往下"，因为没有哪一步会因此停下来。

行业口径（Anthropic / OpenAI 对 clarifying question 的一致建议）也是这个方向：能自己查、
能按既定默认推出的不要问；**答案决定下一步而数据/规范/既定默认里都没有依据时，必须问，
不要把它留在结论里**。本票按这条写，而不是写"多问问用户"。

## 做什么

1. **`examples/demo/reconcile/customer-recon-2026-11.csv` 加一列 `claim`**：只在两条冲突行上填
   （`R-202611014` 客户称"票已冲红、钱没退"；`R-202611034` 客户称"从未收到"），其余行留空。
   不改金额、不改状态、不改行数——3 条 / 1,935.00 必须一分不动；`compare.py` 走 `csv.DictReader`，
   多一列不影响四段比对与合计。
2. **`examples/skills/reconcile-triage/SKILL.md`**：把「拿不准就问」这类软话改成硬句式——
   归因里出现「待确认」就先问，不许先写进正文或说明文件再继续；同时说明 `claim` 列的含义，
   以及"与我方 `status` 冲突时规范里没有裁决依据"。
3. **`AskUserTool` 的工具描述加一条 usage note**（条件式、指名工具）：答案决定下一步而
   数据/规范/既定默认都没有依据时必须在这里问，不要把问题写进回复等人回。边界也写清
   （能从工具与规范推出的不要问，避免它变成什么都问）。
4. **台账复位**：删掉 `ledger.csv` 里 2026-12-04 那行（recon30 追加的），回到预置的两行历史。
   否则「这一月已登记」会让第 7 步（要动台账 → 审批）永远不发生。
5. **`README-demonstration.md` 第六节**改回「演问人」，并记下 recon31 这次失败与这次为什么成立。

**不改**：CSV 的金额/状态/行数、`compare.py`、`register.sh`、`refundStatusBreakdown` 的签名、
系统提示词（只动工具描述：它只在模型考虑这个工具时被读，不占每轮 token、不动 prompt 指纹）。

## TDD 用例清单

| 判什么行为 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 加列没动数字：仍是 3 条 / 1,935.00，客户 116 条 / 205,828.00 | 手跑 `python3 examples/skills/reconcile-triage/scripts/compare.py --ours examples/demo/reconcile/refunds-2026-11.csv --theirs examples/demo/reconcile/customer-recon-2026-11.csv` | 差异不是 3 条 / 1935.00 | ✅ |
| `claim` 只在两条冲突行上有值 | 手数 `claim` 非空行 | 0 行或超过 2 行 | ✅ |
| 技能里是硬句式，不是「拿不准就问」 | `grep -n "先问再写" examples/skills/reconcile-triage/SKILL.md` | 命中 0 | ✅ |
| 工具描述里有条件式那一条 | `grep -n "before" claw4j-agent/src/main/java/io/github/claw4j/agent/question/AskUserTool.java` | 命中 0 | ✅ |
| 台账回到「本月未登记」 | `tail -1 examples/demo/reconcile/ledger.csv` | 末行还是 `2026-12-04,2026-11,…` | ✅ |
| 实跑里第 6 步真的停下问 | 跑一局新会话：`curl /api/chat/questions` 非空，`audit_event` 有 `AskUserQuestionTool` 的 `tool_action` | 仍是 0 条 | ✅ |
| 问完才写说明与登记 | 同一局的审计顺序：`AskUserQuestionTool` 在 `register.sh` 与 `Bash` 写文件之前；台账新行的 note 与答案一致 | 先写文件、后问 | ✅ |

复核：2026-12-05 12:23–12:30 跑 `recon32`（`CHAT=recon32 bash /tmp/probe/demo4.sh`，重启后的实例
PID 82157，`CLAW4J_RAG_RERANK_TIMEOUT=6s`）。工具序：
`MemoryView×2 → Glob → Read×5 → toolSearchTool → Glob → Skill → Glob → refundStatusBreakdown →
Bash×2 → toolSearchTool → Bash×2 → recall_session → AskUserQuestionTool → Read×2 → Bash×2`。

- **第 6 步成立**：12:24:37 提问 2 题（driver 按题干答了两行），`AskUserQuestionTool` 在审计里
  `started → succeeded`（seq 138/139），**在我方与客户对不上的两笔上问"按哪边记"**。
- **问之后才动台账**：12:25:06 `register.sh` 被拦成待批，批准后 `rerun:` 那一轮落行
  （`2026-12-05,2026-11,1,399.00`），note 与答案一致（"399 待验收后冲减"）。
- 7/7 判据全绿。`./scripts/verify.sh` 全绿（641 条票面引用对得上，失败/错误/跳过 0）。

## 缺口

- **第 7 步的"不重复登记"没守住**：续跑那一轮又申请了一次 `register.sh`（`--diff-count 3
  --diff-amount 1935.00`），等于给同一个月追加第二行，note 里还编了两条"无签收凭证剔除"。
  这次靠人**拒绝**挡住（`denied`），不是靠约束。要让它自己守住，得在 `register.sh` 里真做
  月份重复校验，或在技能里把"本月已登记 → 不再申请"写成硬判据（票 06 的口径只写了"已登记则不重复"，
  模型没当硬规则）。
- **被拒之后编造原因**：它把"审批被拒"解释成"`register.sh` 内置防重复校验检测到已登记、主动中止"——
  脚本里没有这个校验。用户给的拒绝理由它也读错了一处（把 1280 说成"唯一有效单号、非重复"）。
  方向没错（先说不执行、再问要不要重做），但**事实是编的**。这是提示词层面的真问题，另开票处理。
- **说明文件路径仍不对**：这一轮把客户说明写成 `examples/reconcile-2026-11-client-note.md`
  （工作区根），不是 `demo/reconcile/client-note-2026-11.md`；而且走的是 `cat > … << EOF`（Bash），
  不是 `Write`——所以第 4 步在这一轮依然没发生。
- **`claim` 是造出来的列**：真实对账单不一定有。它演的是"异议以结构存在"这件事；
  真要产品化，得让客户对账导入把备注落成一列，那是另一件事。
- **第 2 步 `TodoWrite` 不靠本票**：这一轮仍然 0 条。它的描述来自社区库 `TodoWriteTool`，
  改它要包一层；本票只负责第 6 步。
