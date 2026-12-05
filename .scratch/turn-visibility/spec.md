# 让页面看见"它怎么想的、它做了什么"

Status: resolved

两张票都照 OpenClaw 的形状做（`/reasoning`、`toolProgressDetail`）。未走 ADR：改的是会话事件流
多一条类型、工具事件多一档正文，没有换接口，也没有动落库结构。`on` 档（推理进历史）要改消息
结构，超出本 feature，见 01「不做什么」。

| 票 | 问题 | 落点 | 状态 |
| --- | --- | --- | --- |
| 01 | 推理只有 trace 看得到，页面上没有 | `TurnEvent.THINKING_DELTA` + 流式逐帧取值（`ModelReasoning` 改通用口径）+ 页面一块推理气泡；开关 `claw4j.agent.reasoning`，默认 `stream` | resolved |
| 02 | 工具调用只有名字与耗时，看不出它拿了什么参数 | 开关 `claw4j.agent.tool-progress`，`raw` 档带参数与结果摘要（截断）；默认 `explain` 与现在逐字一致 | resolved |

## 为什么要做

用户在 demo 页面问了一句对账，看到的是：

```
▾ 工具调用
  Glob
  Glob · 26ms
```

没有推理，工具也只有名字与耗时。而 WorkBuddy 同类界面能看到"它在想什么、每一步之前在想什么"。

## 查下来三件事同时成立

1. `TurnEvent` 的常量表里没有推理那一条（`claw4j-core/.../domain/turn/TurnEvent.java`）；
2. 唯一的取值点在 `LlmContentObservationHandler#onStop`，写到 span 属性 `claw4j.reasoning`，
   只进 Jaeger / Langfuse；且流式下 `model.getResponse()` 是 null，这条连 trace 都写不进去；
3. 工具事件只带名字是 `TOOL_STARTED` 的注释写明的设计（参数里有路径、有 SQL、有要执行的命令），
   但 OpenClaw 另有 `toolProgressDetail` 一档能放开。

所以缺的不是数据，是**两个开关**。

## 对照表（OpenClaw → 我们）

| 能力 | OpenClaw | 我们现在 | 改哪边 |
| --- | --- | --- | --- |
| 推理档位 | `/reasoning on\|off\|stream`，默认 `off`；`agents.defaults.reasoningDefault`、`agents.entries.*.reasoningDefault`、会话覆盖 | 没有 | 加 `claw4j.agent.reasoning`，只做 `off`、`stream` 两档，**默认 `stream`**（本仓决定，理由见 01） |
| `stream` 的行为 | 生成过程中流式推推理预览；结束后预览消失，历史不留 | — | 逐帧发 `thinking.delta`；`run.finished` 后气泡留在页面上但不再续，刷新即无（事件流按 ADR-0072 不落库，本来就没历史） |
| `on` 的行为 | 推理作为独立一条消息发出，带 `Thinking` 前缀，历史保留 | — | **不做**：要往 `ai_message` 里存推理，是另一件事（见 01）。配 `on` 在启动期被拒，不静默当 `stream` |
| 工具详情 | `agents.defaults.toolProgressDetail: explain\|raw`（默认 `explain`）；`/verbose on\|full` 另管转发 | 等价 `explain`（名字 · 耗时） | 加 `claw4j.agent.tool-progress`，`explain`（默认）/ `raw`（带参数与结果摘要，截断） |
| 推理的取法 | provider 自定义 payload | `ModelReasoning.of` 认 `DeepSeekAssistantMessage` | 改成框架的通用口径 `AssistantMessage#getReasoning()`（2.1 已把它标 forRemoval） |
