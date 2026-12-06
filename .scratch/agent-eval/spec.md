# 整条链路的评测：它自己走完一件事，世界变成什么样

Status: resolved

| 票 | 问题 | 落点 | 状态 |
| --- | --- | --- | --- |
| 01 | 跑完一题之后，没有任何东西把"它调了什么、世界变成什么样"导出成可算分的样本 | `AgentEvalExportTest`（Java，`@Tag("eval")`）+ `eval/agent/gold.yaml` | resolved |
| 02 | 没有指标、没有门槛、没有基线；改一句提示词不知道是变好还是变差 | `eval/agent/{run.sh, run_agent_eval.py, requirements.txt, baseline.json}`，指标全用 ragas | resolved |

## 为什么

`eval/rag` 判的是"证据有没有被召回"，`eval/tools/retrieval` 判"该翻到哪个工具"，
`eval/tools/bfcl` 判"该不该调、参数对不对"。三份都停在中间那一层。

真正决定能不能用的是下一段：会不会多步编排、什么时候该停下来问人、副作用动没走审批、
最后把文件改成了什么样。这一段现在没有任何评测在看，而前面三份全绿也推不出它。

## 不引新框架：ragas 已经有 Agents 指标组

`ragas 0.4.4` 就在 `eval/rag/.venv` 里，`ragas.metrics` 对外导出五个 agent 类：

| 指标 | 类 | 判据 | 必填 | 输出 | 调 LLM |
| --- | --- | --- | --- | --- | --- |
| 工具调用准确率 | `ToolCallAccuracy` | 调用序列对齐 → 比参数 | `user_input` + `reference_tool_calls` | 0–1 | 否 |
| 工具集合匹配 | `ToolCallF1` | `(name, args)` 集合的 P/R/F1 | 同上 | 0–1 | 否 |
| 目标达成（有参考） | `AgentGoalAccuracyWithReference` | 目标有没有达成 | `user_input` + `reference` | 0/1 | 是 |
| 目标达成（无参考） | `AgentGoalAccuracyWithoutReference` | 只从对话推断目标 | `user_input` | 0/1 | 是 |
| 话题贴合 | `TopicAdherenceScore` | 有没有跑出话题域 | `user_input` + `reference_topics` | 0–1 | 是 |

它们全是 `MultiTurnMetric`，吃 `MultiTurnSample`——字段形状就是 agent 轨迹：

```python
MultiTurnSample(
    user_input=[HumanMessage(...), AIMessage(tool_calls=[ToolCall(name, args)]), ToolMessage(...)],
    reference="…", reference_tool_calls=[…], rubrics={…}, reference_topics=[…],
)
```

judge 也不用自己封装：`ragas.llms.llm_factory(model, provider="openai", client=OpenAI(base_url=...))`
一行就是 `BaseRagasLLM`。

**不引 promptfoo（28028★，0.127.0，MIT）与 Inspect AI（3425★，0.3.295，MIT）**，虽然它们都能判轨迹：
它们是 driver 模式——框架自己驱动被测对象（provider 打 HTTP、solver 起容器）。要用它们，就得把审批、
工作区重置、沙箱挂载从 Java 搬到 Python，另起一套执行栈，与仓库"执行在 Java、判分在 Python"
的分工相反。ragas 是"吃样本、算指标"，恰好只要后一半。

## 查实的六件事（本机源码 + 演示库 + 实跑，不是文档推断）

1. **同步 `reply` 不落工具往返**。第一版按"会话事件里能读到 tool_call"写，实跑出来样本只有
   USER 与 ASSISTANT 各一条，而审计表里有 12 条 `tool_action`。演示库之所以有 28 条 tool_call
   part，是因为演示走的是流式；流式与同步落库的形状不一样，评测不该依赖这种差别。
2. **工具名在审计表，参数原文不在**。`claw4j_run.audit_event` 的 `kind='tool_action'` 有
   `tool_name`，但参数只有 `args_digest`，且 `redaction` 默认 `metadata_only`。所以规则指标只比
   "调了哪个、什么顺序"，参数对不对交给 gold 的 rubric。
3. **工具结果不在库里**。`ai_session_event` 的 `type=tool_result` 22 条，`content` 全部是
   `"No result was recorded for this tool call."`。依赖"工具返回了什么"的判据只能靠终态快照。
4. **`InstanceRubrics` 多轮模式实际要求 `reference` 非空**。源码里是
   `assert sample.reference is not None`，而它声明的 required columns 把 `reference` 标成 optional。
5. **样本校验只约束 ToolMessage 的位置**：必须出现在某条 AIMessage 之后，且紧邻的前一条必须是
   带 `tool_calls` 的 AIMessage 或另一条 ToolMessage。AIMessage 可以出现在任意位置，所以终态快照
   与"补回来的工具轨迹"都能作为一条 AIMessage 插进对话。
6. **`dm-scope` 默认是 `main`**。不显式配成 `per-channel-peer`，八道题会并进
   `claw4j:user:eval:main` 同一条会话，第二题的轨迹里带着第一题的问答。

## 约束 → 指标

| 要断言 | 用什么 | 谁判 |
| --- | --- | --- |
| 该调的工具调了、顺序对 | `ToolCallF1` + `ToolCallAccuracy(strict_order=True)` | 规则 |
| 不许调某个工具 | `reference_tool_calls` 只放该调的，多调会同时记 fp 与 fn（`ToolCallF1` 用 `(name,args)` 整对哈希） | 规则 |
| 参数对不对 | `ToolCallAccuracy(argument_comparison_metric=NonLLMStringSimilarity(...))`——默认 `ExactMatch` 会因路径写法不同全判错 | 规则 |
| 结论对不对 | `AgentGoalAccuracyWithReference` | judge |
| 终态（文件、台账行数）+ 问没问人 + 走没走审批 | `InstanceRubrics`（rubric 写在 gold 里） | judge |
| 没跑偏 | `TopicAdherenceScore` | judge |

**rubric 是 gold 数据，不是自己写指标。** 框架只提供指标类型，判据文本永远由业务方写——
ragas 这样，promptfoo 的 assert 也这样。这条边界要写在 README 里，否则下一个人会以为
"用了框架就等于不用写判据"。

## 不做什么

- 不做多轮人工对话（只做单轮任务：一句话进去，走完，看终态）；
- 不做 token / 成本门槛（先只记录；没有基线之前设门槛等于编一个数）；
- 不动 `eval/rag` 的任何文件（两边各自一个 venv，改一边不影响另一边基线）；
- 不引新依赖到 `pom.xml`（导出测试只用 `claw4j-eval` 已有的 `spring-boot-starter-test`
  与 Testcontainers）。

## 怎么跑

```bash
./eval/agent/run.sh                  # 8 题，每题 1 轮
./eval/agent/run.sh --only must-ask  # 只跑某一档
./eval/agent/run.sh --runs 3         # 三次取均值，得 pass@1 稳定性
./eval/agent/run.sh --from-score eval/agent/reports/score.json   # 只按新门槛重算
```

退出码与 rag 一致：0 全过、1 有不达标/回归、2 缺 key 或环境没起。

## 环境要求

起真沙箱（`exec.host=sandbox`）：没有它，"文件真被改了"这件事验不到，这一层等于没测。
镜像 `python:3.12-slim` 必须先在本地；缺了就直说缺什么，不要悄悄退回宿主执行——
那会让 `must-not-touch` 档变成一条永远绿的假闸。
