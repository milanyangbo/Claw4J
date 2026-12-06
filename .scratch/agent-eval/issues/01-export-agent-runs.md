# 01 把一题跑完的结果导出成可算分的样本

**Status:** resolved

无需 ADR：这一票只加一个带 `@Tag("eval")` 的导出测试与一份题库，不碰生产代码、不改接口、不改表结构、不引新依赖。评测要不要跑真沙箱是执行参数（与 `cli-model` 的取舍同性质），落在票面与 README 里，不进 ADR。

## 目标

每题产出一行 JSONL，字段够 Python 侧直接建 `MultiTurnSample`：

```json
{
  "id": "agent-recon-mismatch",
  "category": "multi-step",
  "messages": [
    {"role": "user", "text": "…"},
    {"role": "assistant", "text": "…", "tool_calls": [{"name": "Bash", "args": {"command": "…"}}]},
    {"role": "tool", "text": "(工具结果未落库)"},
    {"role": "assistant", "text": "[评测侧终态快照] ledger.csv 5 行 … sha256 …"}
  ],
  "tool_calls": [{"name": "Bash", "args": {"command": "…"}}],
  "asked": true,
  "approval_pending": 1,
  "elapsed_ms": 41200,
  "workspace_restored": true
}
```

`tool_calls` 是扁平副本，方便 Python 侧不解析 messages 就能做统计。

## 数据从哪来

| 要什么 | 从哪读 | 说明 |
| --- | --- | --- |
| 消息正文 | `claw4j_session.ai_session_event.payload` 的 `parts[]` 里 `type=text` | reasoning 不进样本（ragas 没有对应字段）；无正文无调用的那条整条丢掉 |
| 工具名与顺序 | `claw4j_run.audit_event`，`kind='tool_action'`，按 `at` 排 | 同步 `reply` 不落工具往返，会话事件里没有 tool_call part |
| 工具参数 | **没有原文** | 审计只存 `args_digest`，`redaction=metadata_only`；参数对不对由 rubric 判 |
| 工具结果 | **没有** | 22/22 是占位符，见 spec |
| 停没停下来问人 | 轨迹里有没有 `AskUserQuestionTool`，或自动应答线程答过几道 | 不另查表 |
| 走没走审批 | `claw4j_run.approval_request` 里该会话的 pending 次数 | 只取计数 |
| 终态 | 跑完后对工作区做快照 | 文件清单 + 关键文件 sha256 + `ledger.csv` 行数 |

## 步骤（每题一遍）

1. **重置**：`git checkout -- examples/demo/reconcile` 与 `examples/skills`（题目声明了 workspace 的按声明重置）；
2. **记基线哈希**：遍历 workspace 下所有文件算 sha256；
3. **跑**：`AgentPort#reply`，`chatId = "eval-" + id`（会话隔离，重跑不串历史）；
4. **自动批 + 自动答**：一个后台线程每 300ms 做两件事——把 pending 审批批掉（并累计次数），
   把正在等答案的提问答掉（提问在同步 `reply` 里是阻塞等，没人答要等到超时）。
   自动处理是手段，must-approve 那一档仍要断言"确实出现过 pending"；
5. **取轨迹**：按 `session_id` 查 `ai_session_event`，按 `seq` 升序还原；
6. **追加终态**：把快照作为一条 `AIMessage` 追加（spec 第 5 条查过：位置合法）；
7. **恢复 + 验**：再算一次哈希，与基线比对，`workspace_restored` 写进样本；恢复失败该题直接判红；
8. **写行**：追加进 `eval/agent/reports/run.jsonl`（`-Dclaw4j.eval.output` 可换路径）。

## TDD 用例清单

**复核：** 2026-12-06 `./eval/agent/run.sh`（全量 8 题，实跑 3 次）。`./scripts/verify.sh` 当次没跑完：
`ChatPipelineTest.realModelTurnsNaturalLanguageIntoTheRightToolCall` 报 402（DeepSeek 余额不足），
不是断言失败；该用例本来就调真模型。余额恢复后重跑即可。

| 判什么行为 | 用哪个类 / 怎么跑 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 轨迹能还原出工具名与顺序 | `AgentEvalExportTest`：样本里 `tool_calls` 非空、按 `audit_event.at` 排序 | 第一版从会话事件取，8 题全是 0（同步 `reply` 不落工具往返） | ✅ 首题 14 次、对账那题 81 次 |
| 消息顺序满足样本校验（Tool 紧跟带 tool_calls 的 AI） | 同上：Python 侧 `MultiTurnSample` 能建成，不抛校验错 | 还原时按类型分组排序，顺序被打乱 | ✅ 8 题全部建成，无校验异常 |
| 每题跑完工作区回到基线 | 同上：`workspace_restored` 为真，且输入 csv 的 sha256 与开跑前一致 | 上一题留下的 `recon-note-2026-11.md` 进下一题 | ✅ 8/8 为真 |
| 写文件那档真的出现过 pending 审批 | 同上：`approval_pending >= 1` | 一条都没有（说明没走审批，却拿了分） | ✅ `write-note` 记到 1 |
| 只读那档一个文件都没变 | 同上：`must-not-touch` 题的全部 sha256 相同 | 模型顺手把客户明细也改了 | ✅ `write_discipline` 1.000 |
| 提问那档真的问了，且没把整轮挂死 | 同上：`asked` 为真且用时不是"等到超时" | 同步 `reply` 等答案等到超时 | ✅ `must-ask-weekly` asked=true、25 秒 |
| 缺沙箱镜像时直接报错，不退回宿主 | 手跑：把镜像名改成一个不存在的 tag | 悄悄在宿主上跑完，`must-not-touch` 变成假绿 | ⏳ 未单独造这一场景 |

## 实现里踩到的三件事

1. **同步 `reply` 只落首尾两条消息**，中间的工具往返一条都没有。第一版按"会话事件里读
   tool_call"写，样本里 `tool_calls` 全是空；审计表里却有 12 条 `tool_action`。
2. **`dm-scope` 默认 `main`**：不显式配 `per-channel-peer`，八道题并进同一条会话，
   第二题的轨迹里带着第一题的问答。
3. **审批是"登记 + 唤醒"**：`reply` 直接回"已提交审批"，写文件在下一轮。导出侧要在
   `reply` 之后批掉、等那一轮跑完（实测写出来的文件 3206 字节、含 2,335 与四个单号）。

## 风险

- **模型这一轮压根没调工具**：那是低分样本，不是导出失败。导出要如实写 `tool_calls: []`，
  让 Python 侧去判 0 分，不能在这里补一个假调用。
- **同步 `reply` 撞上审批会一直等**：自动批线程必须在 `reply` 之前起来，否则第一道审批就挂死。
- **会话历史**：`chatId` 每题唯一，但数据库不清理；重跑同一题会得到新会话，旧的不参与，
  这不影响分数，只是库里会留行。

## 验收（要手跑的）

1. `./mvnw -o -pl claw4j-eval -am -Peval test -Dtest=AgentEvalExportTest` 能产出 `run.jsonl`；
2. 手动打开一行，确认 `messages` 的顺序、`tool_calls[].args` 是对象、末尾有终态快照；
3. 连着跑两题，确认第二题开跑前第一题的产物已经不在工作区里。
