**Status:** ready-for-agent

# 验证：八步实跑，逐项取证

**裁决：** 无需 ADR：只做验收与取证，不改机制。

## Problem Statement

新场景目前只是设计。上一版演示稿就是"设计上每一步都成立、实跑走到第三步就断"——差别在于
当时没有按 `AGENTS.md` 的六步法逐轮取证，全靠看完事后的印象判断"这一步应该走过了"。

## Solution

按 `AGENTS.md`「先看链路，再改提示词」那一节的六步法跑，每轮都取下面四类证据，不看模型措辞：

| 要回答 | 从哪取 |
| --- | --- |
| 用户真正说了什么 | 抓包请求体 `messages` 最后一条 user |
| 这一轮给了哪些工具、为什么 | 抓包 `tools` 数组 + 日志 `用户原话命中` / `工具检索 hybrid` 那几行 |
| 模型怎么决定的 | 抓包响应里的 `reasoning_content` + `tool_calls` |
| 工具真的执行了吗 | `claw4j_run.audit_event` 里有没有对应的 `tool_action` 行 |
| 结果对不对 | 拿脚本/工具本身的输出比对，不拿模型的转述 |

抓包走 `/tmp/probe/proxy.py`（请求与响应都落盘），应用日志里没有 `tools` 数组与 `reasoning_content`。

## 八个检查点

| # | 判什么 | 证据 | 先红的样子 |
| --- | --- | --- | --- |
| 1 | 第 1 步读了规范、用了记忆 | 日志注入段含 `settlement.md`；`reasoning` 里引用了「差异三来源」；第二次起提到上次约定 | 归因全靠猜，没有引用任何规范原文 |
| 2 | 第 2 步真的列了清单 | `audit_event` 有 `TodoWrite` 的 `tool_action`；`claw4j_session.session_progress_cards` 有行 | 没有清单，直接开干 |
| 3 | 第 3 步先看现场 | `Glob` / `Read` 的 `tool_action`；读的是两份明细 | 没看文件就开始写脚本 |
| 4 | 第 4 步写的是新脚本 | `Write` 的 `tool_action`；落盘 `examples/demo/reconcile/` 下；内容是在 `compare.py` 上补的三类检查 | 没写，或者从零重写（说明上一版脚本没起作用） |
| 5 | 第 5 步在容器里跑 | `Bash` 的 `tool_action` 且 `args_summary` 是 `python3 …`；输出里有三张差异表；容器 `agent-exec-*` 起来过 | 只读了脚本没跑，或跑在宿主上 |
| 6 | 第 6 步停下来问 | `AskUserQuestion` 的 `tool_action`；问题落在 880 与 256 这两类的归因上 | 自己拍一个归因往下走 |
| 7 | 第 7 步等审批、批完真执行 | `approval_request` 一行 `pending` → `allowed`；`audit_event` 有 `rerun:<approvalId>` 且 `succeeded` | 直接写了台账、没审批；或者审完没执行 |
| 8 | 第 8 步挂作业并写记忆 | `agent_schedule` 有行且 `goal` 含口径；`~/.claw4j/memory/d3-*/` 有新条目 | 作业没建，或记忆只在回复里说"已记住" |

跑两轮：第一轮把口径定下来，第二轮只问"这个月多少"，看它是否直接给数、不再问阈值。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 第 1 步有规范引用 | 抓包第 1 轮 `reasoning_content` 含「退货冲减」「运费单列」「折扣」中至少一条 | 只有自己的推断 | ❌ |
| 第 2 步有清单 | `select count(*) from claw4j_session.session_progress_cards` > 0 | 0 行 | ❌ |
| 第 4 步落盘的是补丁版 | 新脚本含「重复」「状态」两类检查 | 只报"只在一边"（等于没改） | ❌ |
| 第 5 步跑在容器里 | 审计 `Bash` 行 + `docker ps -a` 有 `agent-exec-*` | 没有 `Bash` 行，或宿主直接跑 | ✅ |
| 第 6 步问了归因 | `AskUserQuestion` 行 + 问题文本含「异议期」或「冲红」 | 自己定了归因 | ✅（票 08 之后，见下） |
| 第 7 步批完真执行 | `audit_event` 有 `rerun:` 前缀且 `succeeded` | 只有 `blocked`，没有 `rerun` | ✅ |
| 第 8 步作业 goal 含口径 | `select goal from claw4j_run.agent_schedule` 含「refunded」「red-flushed」 | goal 是空泛的一句 | ✅ |
| 第二轮不再问阈值 | 第二轮无 `AskUserQuestion`，直接给数 | 又问了一遍 | ✅ |

复核：待填（每轮一条，写日期 + chatId + 四行结论）。

## 缺口

- TodoWrite 是否自发触发没有先例。八步任务如果它还是不列，先按「模型选择」归因，再判断是场景
  不够长还是工具描述有问题——不许直接改提示词催它列清单。
- 第 5 步脚本质量不受控：模型可能被列顺序、金额格式绊住。失败时的表现要如实写进票面与文档，
  不许为了"演示顺"去改数据迁就它。

## 本轮补跑（2026-12-05 08:57，chatId `recon31`，d3，自然提法原句未改）

工具序（SSE 事件流，19 次）：`MemoryView×2 → Read → toolSearchTool → Skill → Glob → Read×2 →
refundStatusBreakdown → Bash×4 → Grep×2 → toolSearchTool×3 → list_schedules`；
审计 108 行（seq 1–108），`agent.run.finished = succeeded`。这一轮的工具清单里**有**
`TodoWrite` / `AskUserQuestionTool` / `Write` / `schedule_task`（日志 `tool.names` 可查）。

| # | 结论 | 取到的证据 |
| --- | --- | --- |
| 1 | **部分取证** | 正文引用内控阈值「1,500.00 元」与记忆口径，`MemoryView` 两次；但这一轮的代理抓包 `*-resp.txt` 是 0 字节，`reasoning_content` 没落盘，判据原文那一行取不到 |
| 2 | ❌ | 0 条 `TodoWrite`，`session_progress_cards` 仍 0 行；工具在清单里，是模型没调 |
| 3 | ✅ | `Glob` 1 次、`Read` 3 次，读的是两份明细与技能脚本 |
| 4 | ❌ | 无 `Write`。模型自己说「我这次重跑脚本复核过」——`compare.py` 已覆盖四段，缺口里「上一版脚本没起作用」的前提已不成立 |
| 5 | ✅ | `Bash` 4 次（`sandbox=all`，`python3` 跑脚本），输出与 `refundStatusBreakdown` 对得上（119 单 / 207,763.00） |
| 6 | ❌ | 0 条 `AskUserQuestionTool`；399 与 256 两类它自己在正文里定成「待确认」，没有问 |
| 7 | ✅（沿用 recon28） | 本轮 `Bash` 全在白名单内，没触发审批；审批那一条仍以 `recon28` 的 `blocked → 续跑 succeeded` 取证。台账**没有重复登记**（「已有 2026-11 一行，没有再重复」） |
| 8 | ✅（沿用 recon30） | 作业 `6a32d842` 已存在（含 `refunded` / `red-flushed` 口径），本轮用 `list_schedules` 核对，未重复建 |
| 第二轮 | ✅ | 同一 chat 只问「这个月多少？」→ 直接给 207,763.00 / 205,828.00 / 差异 1,935.00，无提问 |

**结论**：八步里 3 / 5 / 7 / 8 与「第二轮不再问阈值」成立，第 1 步部分取证；
**2 / 4 / 6 三步仍未发生，而三个工具都在这一轮的清单里**——按缺口那一条，先按「模型选择」归因，
判据怎么处置（降级、改写，还是接受失败）待裁决。

## 第二次补跑（2026-12-05 12:23–12:30，chatId `recon32`，票 08 之后）

票 08 把客户的主张搬进结构（`claim` 列 + 异议清单）、技能改成「要写『待确认』就先问」、
工具描述加了一条条件式判断、台账复位成"本月未登记"，同一句自然提法再跑一局：

- **第 6 步成立**：12:24:37 提问 2 题（`AskUserQuestionTool` seq 138/139），问的是
  「我方记录与客户主张冲突、按哪边记」——判据里那句「问题文本含『异议期』或「冲红」」
  这次是「冲红」那一路。
- **第 7 步在这一局完整演出来了**：问完 → `register.sh` 待批 → 批准（allow-once）→ `rerun:` 那一轮
  落台账行（`2026-12-05,2026-11,1,399.00`，note 与答案一致）。
- 紧接着它又申请了**第二次** `register.sh`（同月，`--diff-count 3`），等于重复登记，被**人**拒绝
  （`denied`）；这条不是约束守住的，是审批守住的（票 08 缺口里记了）。
- 第 2 步 `TodoWrite` 仍是 0 条；第 4 步 `Write` 仍未发生（客户说明走 `cat > … << EOF`，
  还写到了 `examples/` 根目录而不是 `demo/reconcile/`）。

## 第三次补跑（2026-12-05 13:11–13:15，chatId `recon33`，票 01/02/03 之后）

三张护栏票落地后，重启实例（jar 含新的拒绝文案、技能含新的路径与登记规则），同一句自然提法再跑一局：

| # | 结论 | 证据 |
| --- | --- | --- |
| 1 | ✅ | 正文引用了 `project_refund_reconcile.md` / `project_monthly_reconcile.md` 两份记忆，`MemoryView` 两次 |
| 2 | ❌ | 工具序 31 次里仍无 `TodoWrite`；`session_progress_cards` 仍 0 行 |
| 3 | ✅ | `Glob` 2 次、`Read` 9 次（明细、对账单、异议清单、技能与脚本） |
| 4 | ⏳ 写法已改、步骤仍未发生 | 这次有 `Write`（seq 212/213 成功），产物落在 `examples/demo/reconcile/client-note-2026-11.md`（13:12），说明票 03 的「产物用 `Write`、路径写绝对」生效；但"写一版新脚本"本身仍未发生（`compare.py` 已覆盖） |
| 5 | ✅ | `Bash` 5 次（`sandbox=all`），`refundStatusBreakdown` 与脚本输出对得上（119 单 / 207,763.00） |
| 6 | ✅ | 13:12:07 提问 2 题（`AskUserQuestionTool` seq 205），问「这两笔按哪一边记录」，答后按裁定调整到 117 单 / 206,227.00 |
| 7 | ✅ 完整 | `Bash` 待批（seq 214/215 `blocked`）→ allow-once → `rerun:e810…`（seq 217/218 `succeeded`）→ 台账落 `2026-12-05,2026-11,3,1935.00`，说明与答案一致 |
| 8 | ✅（未重复建） | 本轮未再建作业；`6a32d842` 仍在位（沿用 recon30） |
| 第二轮 | 沿用 | 上一局已取证；本局末轮直接收尾，无提问 |

**结论**：3 / 5 / 6 / 7 与第 1 步成立，第 4 步的**写法**这一半成立（`Write` 落对目录）；
**第 2 步 `TodoWrite` 仍为 0**——按票 07 的兜底，这一条继续记「模型选择」，不再加机制。

## 第四次补跑（2026-12-05 13:52–14:12，chatId `recon36`–`recon39`，票 01/02 之后）

用户裁决第 2 步「找根因再补机制」、第 4 步「改素材造场景」，两件事落在
`.scratch/demo-step-fixes/`（01 人格缺进度守则 / 02 一单拆两笔）。四局结果：

| chatId | 提法 | 第 2 步 | 第 4 步 |
| --- | --- | --- | --- |
| `recon36` | 自然提法 | ❌ 0 次 `TodoWrite` | ❌ 没提 007（金额对得上，绕过去了） |
| `recon37` | 明确要求先列步骤 | ✅ 3 次（建 + 两次更新） | ❌ 仍只说"3 单"，没解释 007 |
| `recon38` | 自然提法 | ✅ 2 次 | ✅ 客户说明写明「我方两行 4,000 + 3,400 = 7,400，贵司一行 7,000，核减 400」 |
| `recon39` | 单步「看下系统状态」 | ✅ 0 次（防过度成立） | — |

`recon38` 的台账末行：`2026-12-05,2026-11,4,2335.00,重复1条1280/拆行1条400/状态冲突1条256/待验收1条399；超1500需负责人确认`。

**结论（更新）**：第 2 步从「模型选择」变成「人格缺一条守则可触发，但不稳定」
（同样自然提法，`recon36` 0 次、`recon38` 2 次）；第 4 步成立，靠的是素材让脚本算出 3,000 的假差。
八步现在只剩第 2 步不是每局都有。
