# 04 新会话的第一句进不了历史

**Status:** open（根因未定）

**裁决来源：** 无。这是缺陷，不是决策。

## 现象

新建一个会话，发第一句：会话行建出来了、模型答了、页面上也看得到回答，但
`claw4j_session.ai_session_event` **零条**，`ai_session.event_version` 停在 **0**。刷新页面，这一轮就没了。

不止第一句：这个会话往后**每一轮都不写**，因为它永远是空的（空 → 不写 → 仍空）。
有历史的会话（`getEvents` 返回 n>0）写得好好的——同一个进程、同一份代码。

## 现场（2026-12-06 23:00，chat=`web-20261206-first-d`）

用一个临时的 `SessionService` 委托打了调用顺序：

```
TRACE create  session=...first-d          ← 会话行建了（SessionTurnAdvisor 在第 1 步）
TRACE getEvents session=...first-d n=0    ← SessionMemoryAdvisor 读到空历史
（没有 TRACE append）                      ← 写事件那一步根本没被调
```

- `event_version = 0`：`INCREMENT_EVENT_VERSION` 一次都没成功过。
- PG 日志：没有外键/唯一约束错误。
- 应用日志：没有 WARN/ERROR（只有 MCP 连不上的噪音）。

## 已排除

| 候选 | 怎么排的 |
| --- | --- |
| 是我的 `PromptComposer` 改动（票 03）引入 | 把这处退回 `chatClient.prompt(String)` 重新打包，新会话首条照样丢 |
| `shouldPersist` 拒了 | `MessageFilter.skipEmptyMessages()` 只过滤"空的 assistant"，对 `UserMessage` 恒为 true；且把 `org.springframework.ai` 开到 DEBUG 之后，日志里没有那条 `Skipping [...] message ... rejected by the configured MessageFilter` |
| 写到了别的 schema | `public` 下只有 `flyway_schema_history`，没有 `ai_session*` |
| SQL 层失败 | `event_version` 没变，说明那个 UPDATE 没跑过，不是它失败 |
| **框架在空会话上就不写** | 单测（`InMemorySessionRepository` + `DefaultSessionService` + `SessionMemoryAdvisor`，空会话 + 一条 user）→ `PROBE events=1 [USER:6]`，**框架会写** |
| 我们某个 advisor 复制 prompt 时丢了 user | `Prompt#copy()` 的 `instructionsCopy()` 对 USER / SYSTEM / ASSISTANT / TOOL 都逐个拷贝，`augmentSystemMessage` 只换 system，都不丢消息 |

## 现在的判断与缺口

`SessionMemoryAdvisor.before()` 第 4 步是
`Message userMessage = PromptHistory.lastUserOrToolResponse(request.prompt().getInstructions())`，
空就跳过写入。单测证明同一条代码在空会话上会写，那真实链路里没写只能是**它拿到的 request 与单测的不一样**：
`instructions` 里已经没有 `UserMessage`。

但模型确实按用户那句话回答了（出站分块是"嗯"），说明**模型收到的 prompt 里有 user**。
这两件事矛盾——要么 user 在 memory 之后又被加回去，要么 memory 用的不是这条 request。
不能拿"大概是 null"当结论去改代码。

已经收窄到"这一层的入参"，剩下要做的只有一处对比。

## 下一步

在两处各打一行 `instructions` 的类型序列（只加日志，不改行为），一次就能定位到是哪一层：

1. `DisclosureToolCallingAdvisor#before`（我们的代码，紧在 `SessionMemoryAdvisor` 外层，order 300 vs 1000）
   —— 它收到的那份里有没有 `USER`。
2. `PromptComposer#compose` 里构造完 `promptText` 之后 —— 链入口那份里有没有 `USER`。

两处都有、memory 却没有：问题在 `InterruptAdvisor` / `ToolCallingAdvisor` 的重建上（那时要看它们怎么处理
"循环里没有历史"的第一轮）。两处都没有：问题在我们自己的 advisor（逐个用同样的日志切开）。

**不许**加"补一条事件"的兜底——那是把这个缺陷藏起来。

## 环境备注

重启时偶发 `Failed to start bean 'webServerStartStop'`：上一个进程还没退干净就起了新的。
等端口空出来再起就正常，与本票无关。

## 验收（修复时补）

- 集成用例：新建会话跑一轮 → `ai_session_event` 有 2 条（user + assistant），`event_version = 2`。
- 真机：新会话发一句 → 刷新后历史还在、侧边栏标题是那句、`/api/sessions/{id}/messages` 返回它。

## 影响

新会话的第一句不进历史、不进侧边栏标题、压缩与召回也看不到。用户看到的是"我说过，它答了，刷新就没了"。
在修好之前，能用的是**已经有历史的会话**。
