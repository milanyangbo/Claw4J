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
| `shouldPersist` 拒了 | `MessageFilter.skipEmptyMessages()` 只过滤"空的 assistant"，对 `UserMessage` 恒为 true |
| 写到了别的 schema | `public` 下只有 `flyway_schema_history`，没有 `ai_session*` |
| SQL 层失败 | `event_version` 没变，说明那个 UPDATE 没跑过，不是它失败 |

## 现在的判断与缺口

`SessionMemoryAdvisor.before()` 第 4 步是
`Message userMessage = PromptHistory.lastUserOrToolResponse(request.prompt().getInstructions())`，
空就跳过写入。所以**大概率 `userMessage == null`**。

但模型确实按用户那句话回答了（出站分块是"嗯"），说明**模型收到的 prompt 里有 user**。
这两件事矛盾——说明我对链上某一段的理解还有缺口，不能拿"大概是 null"当结论去改代码。

## 下一步

1. **包一层 `SessionMemoryAdvisor`**（不要再用委托 `SessionService` 的探针：那次把 bean 换成了包装类，
   框架内部若有 `instanceof` 判定就会被带偏，结论只能当方向），打印 `before()` 入参的
   `instructions` 类型序列与每条的文本长度。
2. 若确认 instructions 里没有 user：查 `RetrievalAugmentationAdvisor` 的
   `augmentUserMessage` 在"请求只有一条 user、历史为空"时的行为——源码里有个
   `if (i == 0) messagesCopy.add(userMessageAugmenter.apply(new UserMessage("")))` 分支，
   值得对着现场核一遍。
3. 定位到哪一层之后再定修法。**不许加"补写一条事件"的兜底**——那是把这个缺陷藏起来。

## 验收（修复时补）

- 集成用例：新建会话跑一轮 → `ai_session_event` 有 2 条（user + assistant），`event_version = 2`。
- 真机：新会话发一句 → 刷新后历史还在、侧边栏标题是那句、`/api/sessions/{id}/messages` 返回它。

## 影响

新会话的第一句不进历史、不进侧边栏标题、压缩与召回也看不到。用户看到的是"我说过，它答了，刷新就没了"。
在修好之前，能用的是**已经有历史的会话**。
