# 02 提问只能轮询：补一条 question.pending 事件，页面删掉定时轮询

**Status:** resolved

**裁决来源：** 无需 ADR：不新增契约，只是把 `AskUserTool` 已经知道的"我要问人了"这件事，
通过既有的 `TurnEventSink` 发出去（`TurnEvent` 里同类事件 `approval.pending` 就是这么发的，
见 `ToolEventObservationHandler#onStop`）；页面侧删掉一段轮询。

## 问题

页面 `pollQuestions()` 无条件 `setTimeout(..., 2000)` 重新排下一轮，跟"有没有题待答、
这一轮在不在跑"都不相关：空闲会话也在打 `GET /api/chat/questions`，每条一次 HTTP span。

根因不在页面——`TurnEvent` 有 `approval.pending`，没有"有题待答"，页面无从被通知，只能反复问。

## 做什么

1. `TurnEvent` 增加常量 `QUESTION_PENDING = "question.pending"`；
2. `AskUserTool` 在 `gate.ask(...)` 之前往 `TurnEventSink` 发一条，正文是"N 个问题 · 等你答"，
   `chatId` 用工具上下文里的 `ContextKeys.CHAT_REF`（与 `ChatEventBus` 的会话键同一个值）；
   `TurnEventSink` 用 `ObjectProvider` 注入，没有汇时提问照旧（保留单参构造给测试与 headless 装配）；
3. 页面：删掉定时轮询；收到 `question.pending` 拉一次 `GET /api/chat/questions` 并渲染；
   `run.finished` / `run.failed` 时收起提问卡；刚订阅上时若快照是 running，补拉一次（覆盖刷新）。

## 不做什么

- 不把题面塞进事件正文：事件是"有东西了"的信号，题面仍走 `GET /api/chat/questions`
  （答复的形状校验、`invalid` 那一套都在那条路上，搬一份出来等于两处判）；
- 不改 `GET /api/chat/questions` 的语义（脚本、看板、刷新兜底都还在用它）。

## TDD 用例清单

| 判什么行为 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 提问时往会话事件流发一条 `question.pending`，带会话键与题数 | `AskUserQuestionTest#questionIsAnnouncedOnTheSessionEventStream` | 0 条事件 | ✅ |
| 没装汇（headless / 测试）时提问照旧，不抛异常 | `AskUserQuestionTest#askingWorksWithoutAnEventSink` | NPE | ✅ |
| 页面里不再有定时轮询 | `grep -c "setTimeout(pollQuestions, 2000)" claw4j-app/src/main/resources/static/demo/index.html` 应为 0 | 命中 1 | ✅ |
| 有题时卡片仍会弹出（由事件驱动） | 手跑：触发一次提问，页面在 1 秒内出卡 | 要等最多 2 秒，或永远不出 | ✅ |
| 空闲时不再打 `GET /api/chat/questions` | 手跑：不动页面 30 秒，`grep "chat/questions" /tmp/demo-app.log` 新增 0 条 | 每 2 秒一条 | ✅ |
| 答完 / 这一轮结束卡片收起 | 手跑：答一次看卡片消失；再跑一局中途 `abort`，卡片也收起 | 卡片挂着不动 | ✅ |

## 复核：2026-12-05 ./mvnw -o -pl claw4j-agent -am -Dtest=AskUserQuestionTest test

同日：

- `./mvnw -o -pl claw4j-agent -am -Dtest=AskUserQuestionTest test` → `Tests run: 15, Failures: 0,
  Errors: 0`（含新增两条）；
- 服务端：订阅 `GET /api/chat/events` 后触发一次提问，流里出现
  `{"type":"question.pending","text":"1 个问题 · 等你答","chatId":"http:ui1"}`；
- 页面（本机 Chrome）：`ui10` 6 秒出卡，内容 `环境 / 用哪个环境 / [生产, 预发]`，答「预发」后卡片收起；
- 空闲 12 秒：`/tmp/demo-app.log` 里 `chat/questions` 新增 **0** 条（改造前是每 2 秒一条）。
