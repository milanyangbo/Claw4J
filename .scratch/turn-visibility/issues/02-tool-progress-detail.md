# 02 工具调用只有名字与耗时，看不出它拿了什么参数

**Status:** resolved

**裁决来源：** 无需 ADR。加一档正文内容，事件类型与判据都不变。

## 问题

`tool.started` 的正文是工具名，`tool.finished` 是"名字 · 耗时"。演示里 LLM 连着调三次 Glob，
页面上三行 `Glob`，看不出这三下分别是去找什么——要判断"它是不是找错地方了"只能去翻 trace。

这个保守默认本身是对的（`TOOL_STARTED` 的注释写明：参数里有路径、有 SQL、有要执行的命令，
而这条流写在 HTTP 上给页面看），但 OpenClaw 有 `toolProgressDetail: explain | raw` 这一档，
我们缺它，就变成"要么全看不到，要么只能改代码"。

## 做什么

1. 配置 `claw4j.agent.tool-progress`：`explain`（默认）/ `raw`；
2. `explain`：与现在逐字一致（名字 / 名字 · 耗时 / 名字 · 耗时 · 失败），不改一个标点；
3. `raw`：
   - `tool.started` 正文 = `名字 · 参数摘要`，参数摘要取 `ToolCallingObservationContext#getToolCallArguments()`，
     压成一个 JSON 对象、超 200 字符截断并标 `…`；
   - `tool.finished` 正文 = `名字 · 耗时 · 结果摘要`，结果取 `#getToolCallResult()`，
     超 500 字符截断；
4. 配错值启动失败，消息里点名 `claw4j.agent.tool-progress`。

## 不做什么

- **不脱敏**：`raw` 就是"把参数和结果原样摆到页面上"，这是显式选择；默认 `explain` 就是为了
  不让它默认发生。票面写清：**开了 `raw`，工具参数与结果会出现在 HTTP 事件流里**。
- 不移植 `/verbose`（工具输出另发一条消息、`full` 才转发）：那是"把工具输出当消息发出去"，
  与"这条事件流只给看进度"是两件事。
- 不做参数的字段级重排或美化：原样摘要，截断即可。

## TDD 用例清单

| 判什么行为 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| `explain` 档正文与改动前逐字一致 | `ToolEventObservationHandlerTest#explainKeepsTheCurrentWording` | 改档时顺手改了标点 | ✅ |
| `raw` 档 `tool.started` 带参数摘要 | `ToolEventObservationHandlerTest#rawCarriesArgumentsOnStart` | 仍只有名字 | ✅ |
| `raw` 档 `tool.finished` 带结果摘要 | `ToolEventObservationHandlerTest#rawCarriesResultOnFinish` | 仍只有耗时 | ✅ |
| 超长参数与结果被截断且带省略号 | `ToolEventObservationHandlerTest#rawTruncatesLongPayloads` | 整段推进事件流 | ✅ |
| 配错值启动失败，点名配置键 | `ReasoningVisibilityTest#unknownToolProgressFailsFast` | 静默回落 `explain` | ✅ |

## 实现说明

- 档位在 `TurnVisibilityProperties` 里解析成一个布尔（`toolProgressDetailed()`），
  `ToolEventObservationHandler` 只认这个布尔——一个键只在一处判。
- 摘要不解析 JSON、不重排：把换行压成空格后截断（参数 200、结果 500）。重排之后与"它实际
  传了什么"就对不上了，而这正是要看它的原因。

**复核：** 2026-12-05 `./scripts/verify.sh`（飘绿）+ `node -e …`（puppeteer 实点 `?chat=raw1`，工具行带参数与结果）。

## 验收（2026-12-05 实跑，本机）

1. **默认 `explain` 与改动前一致**：单测逐字比对（`explainKeepsTheCurrentWording`），
   真跑那一局 `?chat=see2` 用的是 `raw`，见下。
2. **`raw` 档页面上看得到参数与结果**：Chrome 实点 `?chat=raw1` 问"用 Glob 列一下
   `demo/reconcile` 下的 csv"，工具框里是
   `Glob · {"pattern": "demo/reconcile/*.csv"}`、
   `Glob · 19ms · "/Users/.../ledger.csv\n/Users/.../customer-recon-2026-11.csv…"`——
   三行 `Glob` 现在能看出三下去找的是不同东西。
3. **配错值启动失败**：`claw4j.agent.tool-progress=full` 在绑定期抛
   `claw4j.agent.tool-progress=full 不支持：取值只有 explain 与 raw（…）`（用例
   `unknownToolProgressFailsFast` 走的是真实绑定路径）。
