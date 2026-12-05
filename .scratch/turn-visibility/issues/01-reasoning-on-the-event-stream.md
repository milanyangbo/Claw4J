# 01 推理过程只有 trace 看得到，页面上没有

**Status:** resolved

**裁决来源：** 无需 ADR。改的是会话事件流多一条类型 + 流式帧多带一个字段，接口形状不变，
落库结构不变（事件流按 ADR-0072 不落库）。

## 问题

模型每一帧都带 `reasoning_content`，但页面上一个字都看不到。

三处证据：

- `TurnEvent` 常量表：`run.started` / `run.snapshot` / `text.delta` / `tool.started` /
  `tool.finished` / `approval.pending` / `question.pending` / `run.finished` / `run.failed` /
  `idle`——**没有推理那一条**；
- `demo/index.html` 的 `onEvent` 里没有对应分支；
- 唯一的取值点在 `LlmContentObservationHandler#onStop`，写成 span 属性 `claw4j.reasoning`。
  `ModelReasoning` 的注释自己写着"流式汇总拿不到时就是 null"，所以 demo 这条流式链路
  **连 trace 里都写不进去**。

同时 `ModelReasoning.of` 认的是 `DeepSeekAssistantMessage`——而该类在 Spring AI 2.1.0 已标
`@Deprecated(forRemoval = true)`，官方口径是 `AssistantMessage#getReasoning()`。

## 做什么

1. `TurnEvent.THINKING_DELTA = "thinking.delta"`，正文就是这一帧的推理增量；
2. `OutboundMessage` 加 `reasoning` 字段（可为 null，不参与 `finalChunk` 语义）；
   **不新增帧**：原文与推理都挂在原来那一帧上，IM 通道不读这个字段，行为一个字不变；
3. `ChatClientAgentPort#streamInLane` 的 `doOnNext` 里逐帧取推理，受开关控制后塞进 chunk；
4. `ChatTurnController#publish` 在 `chunk.reasoning()` 非空时 emit `thinking.delta`；
5. 页面：推理单独一条气泡（等宽、弱化配色），**默认展开**；随 `run.finished` 停止追加，
   但不删除、不折叠——这一轮里还能回看，刷新即无（本来就没有历史）；
6. `ModelReasoning.of` 改成通用口径：`getReasoning()` → `ReasoningPart::text` 拼接（原文为空时退回
   `summary`），不再 `instanceof DeepSeekAssistantMessage`；
7. 配置 `claw4j.agent.reasoning`：`off` / `stream`，**默认 `stream`**。

## 实现时改掉的两处（票面同步）

- **配置收成 String 再自己解析，不直接绑枚举。** 枚举绑不上时 Spring 抛的是
  `Failed to bind properties under 'claw4j.agent'` 加一串反射路径，看的人得先知道有这个键才能
  对号；自己解析能说到 `claw4j.agent.reasoning=on 不支持：取值只有 off 与 stream（on 要把推理
  作为独立消息存进历史，本仓还没做；不写就是 stream）`。这也让"配错的消息里点得出是哪个键"
  这条验收真能成立。
- **推理从 agent 侧直接进事件流，没动 `OutboundMessage`。** 原计划让流式帧多带一个字段、由
  `ChatTurnController#publish` 转事件；查下来 `chatRef` 就是 `message.chatId()`（`send` 里
  `String chatRef = inbound.chatId()`），于是 agent 拿着 chatId 就能发到对的会话，
  不必碰出站消息的形状（6 处直接构造、4 个工厂，还牵着 IM 通道与 `/api/chat` 的响应体）。
  与 `ToolEventObservationHandler` 同一个出口、同一条路。

## 为什么默认开（与 OpenClaw 的 `off` 不同）

OpenClaw 默认 `off`，是站在 IM 通道与成本的角度：推理对终端用户多数时候是噪音。
本仓的 demo 页面是**给人看这一轮怎么走**的窗口，默认看不到就等于这个能力不存在——
用户已经明确要求默认打开。

只影响 `claw4j.agent.reasoning`：IM 通道从来不看 `OutboundMessage#reasoning`，所以对它们默认值
没有变化。

## 不做什么

- **不做 `on` 档**（推理作为独立消息、历史保留）：要往 `ai_message` 里存推理，得改消息结构
  与 `TurnEvent` 的"不落库"前提（ADR-0072）。配 `on` 会在启动期被拒（`IllegalArgumentException`），
  不静默当成 `stream`——见 AGENTS.md「拼错不回落」。
- **不做推理的裁剪与摘要**：发多少收多少，不截断。截断会让"它算错了"看起来像"它没算"。
- **不给 IM 通道发推理**：`OutboundMessage#reasoning` 只是给 HTTP 事件流用的载荷。

## TDD 用例清单

| 判什么行为 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 流式帧里的推理被认出来（通用口径，不认 DeepSeek 类型） | `ModelReasoningTest#readsReasoningThroughTheFrameworkAccessor` | `of()` 只认 `DeepSeekAssistantMessage`，普通 `AssistantMessage` 带 `ReasoningPart` 返回 null | ✅ |
| 只有摘要时取摘要；没有推理是 null 不是空串 | `ModelReasoningTest#fallsBackToTheSummary`、`#absentReasoningIsNull` | null / 空串混用，页面出空气泡 | ✅ |
| 默认就发推理，且正文是该帧原文 | `ReasoningVisibilityTest#reasoningIsOnByDefault` | 页面上一条推理都没有 | ✅ |
| 推理先于第一个正文块到达 | `ReasoningVisibilityTest#thinkingArrivesBeforeTheAnswer` | 顺序反了，读起来像"先说后想" | ✅ |
| 开关 `off` 时一条推理事件都不发，正文照常 | `ReasoningVisibilityTest#offSendsNoThinkingEvents` | 没有开关 | ✅ |
| 没有事件沉口时照常回答 | `ReasoningVisibilityTest#noSinkMeansNoEventsButTheAnswerStillFlows` | 加事件依赖把最小装配打红 | ✅ |
| 不配任何键时推理开、工具只报名字 | `ReasoningVisibilityTest#defaultsTurnReasoningOn`、`#unknownToolProgressFailsFast` | 默认 `off` | ✅ |
| 配了 `on` 启动期就失败，消息里点得出是哪个键 | `ReasoningVisibilityTest#onIsRejectedAtBindingTime` | 静默当成 `stream` | ✅ |

**复核：** 2026-12-05 `./scripts/verify.sh`（飘绿）+ `node /tmp/uiprobe/thinking.js think2` + `python3 /tmp/probe/drive.py see2` + `bash /tmp/probe/off-check.sh`。

## 验收（2026-12-05 实跑，本机）

1. **页面上先推理、再工具、再正文**：Chrome（puppeteer-core，`/tmp/uiprobe/thinking.js`）实点
   `?chat=think2` 问一句"判断一笔退款该不该计入已退金额时你会看哪几件事"，15 秒时推理块
   `label=思考中 active=true 长度=1233`，20 秒后 `label=思考 active=false 长度=1616`——
   **结束后留在页面上**，不再增长。
2. **事件流上真有 `thinking.delta`**：`?chat=see2` 跑完整一局对账，SSE 里
   `thinking.delta` 9581 条、`tool.started/finished` 各 117/109、`question.pending` 1 条、
   `approval.pending` 8 条、9 轮全 `succeeded`。拼接后开头 60 字只出现 1 次——是增量，不是累积。
3. **`off` 档一条都不发**：`CLAW4J_AGENT_REASONING=off` 重启，同一句话事件流里
   `thinking.delta` 0 条，`text.delta` 147 条、`run.finished` 正常。
4. **`on` 档起不来且点名**：`CLAW4J_AGENT_REASONING=on` 启动，退出码 1，日志里是
   `Reason: java.lang.IllegalArgumentException: claw4j.agent.reasoning=on 不支持：取值只有
   off 与 stream（…）`。

过程中改掉一处票面没写到的行为：`run.finished` 原来无条件 `reloadHistory()`，而它是
`innerHTML=''` 再按落库历史重画——推理与工具都不在历史里，于是这一轮刚看完的过程会被抹掉。
改成"已经流式显示过正文的轮次不重绘"，命令回执那类没有流式正文的轮次照旧重绘。
