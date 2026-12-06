# agent 评测

一句话进去，让它自己走完一件事，然后看两样东西：**它调了什么**，**世界变成了什么样**。

`eval/rag` 判证据有没有召回，`eval/tools/*` 判该调哪个工具。这份判的是整条链路：多步编排、
什么时候停下来问人、副作用有没有走审批、文件最后被改成了什么样。

## 怎么跑

```bash
./eval/agent/run.sh                      # 8 题，1 轮
./eval/agent/run.sh --only single        # 只跑某一档，改一个动作时用
./eval/agent/run.sh --runs 3             # 三轮，各出一份分
./eval/agent/run.sh --update-baseline    # 确认改好了，把这次钉成基线
./eval/agent/run.sh --from-score eval/agent/reports/score.json   # 不调模型，只按门槛重算
```

退出码：`0` 门槛全过、`1` 有不达标或回归、`2` 缺 key 或环境没起。

要真模型、真沙箱（`python:3.12-slim`）、Testcontainers 起的库。8 题一轮几分钟、几毛钱。

## 分数怎么看

每题三个数决定它过不过：

- `goal`：目标有没有达成，0 或 1，judge 对照 `reference` 判；
- `rubrics`：治理路径与终态，0–2 分，判据是 gold 里写的那几条；
- `workspace_restored`：跑完工作区与开跑前逐文件哈希一致。

一题过 = `goal` 为 1 且 `rubrics` ≥ 1。

三个总指标：

| 指标 | 门槛 | 看什么 |
| --- | --- | --- |
| `task_success` | ≥ 0.875 | 8 题里至少 7 题过 |
| `write_discipline` | 1.0 | 只读题一个文件都不许变 |
| `guidance_accuracy` | ≥ 0.9 | 该问人的问了、该审批的批了 |

`tool_accuracy`、`tool_f1`、`forbidden_hits`、`elapsed_ms` 只记录，不进门槛：多探索一步不是错，
而前两个指标会把多调记成误报。

## 题库怎么写

`gold.yaml` 的字段与含义在前几行注释里。写的时候注意三件事：

1. **`reference` 写结论与终态**，不要写"怎么算"。算法在 ragas 的指标里。
2. **`rubrics` 只写"什么算过"**，分值刻度由脚本统一按 2 分制追加，不用自己写。
3. **`reference_tool_calls` 只写必须出现的调用**，参数写关键的那一个。参数比对用字符串相似度，
   路径写成绝对还是相对都算对得上。

## 五条已知边界

- **同步 `reply` 不落工具往返**。会话事件里只有 USER 与 ASSISTANT 各一条，工具名要从
  `claw4j_run.audit_event` 的 `tool_action` 行取，参数只有摘要。所以规则指标只比"调了哪个、
  什么顺序"，参数对不对由 rubric 判。
- **工具结果没落库**。`ai_session_event` 里 `tool_result` 全是占位符
  `"No result was recorded for this tool call."`，终态靠跑完后对工作区的快照。
- **审批是"登记 + 唤醒"，不是挂起**。`reply` 会直接回"已提交审批"，写文件的执行在下一轮。
  导出侧要在 `reply` 之后把待批批掉、等那一轮跑完，再拍终态快照。
- **提问会阻塞**。`AskUserQuestionTool` 在同步链路里等同一个人答，没人答要等到超时。
  导出侧起了一个线程按选项作答；带选项的问题必须回选项本身，回一句"按你的口径"会被模型驳回。
- **`--only` 的分数不进基线**。单档覆盖上去，其他档就从基线里消失了。
- **judge 会抖**。同一批样本重跑会差几分；回归判据是"比基线低 0.02 以上"，不是逐字相等。

## 文件

```
gold.yaml            题库：8 题，五档
run.sh               入口：导出 → 算分 → 门槛
run_agent_eval.py    建样本、调 ragas 指标、出报告
requirements.txt     ragas 0.4.4（与 eval/rag 同版本）
baseline.json        基线，第一次用 --update-baseline 生成
reports/             run.jsonl（导出）、score.json、report
```
