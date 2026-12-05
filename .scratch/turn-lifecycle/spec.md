Status: resolved

# 一轮的生命周期不绑在连接上

## Problem Statement

一次实跑暴露的：流式默认 `stream-timeout` 60 秒，模型跑到第 60 秒被切断，客户端拿到 `503`，
库里一条审计都没写，那一轮 7160 个 token 白烧。根因不是超时值，是三处叠在一起：

- **超时会中断模型调用**（`onTimeout` → `cancel(true)`）。
- **客户端离开也会中断**（`onError` / `onCompletion` 同样是 `cancel(true)`）：切页面、刷新、
  网络抖一下，这一轮就没了。
- **没有"这一轮还在跑吗"的答案**：会话回看只读已落库的消息。

对照 OpenClaw：一轮跑在会话里，transcript 是 append-only 消息日志，客户端重连**读 transcript**，
不把断掉的流接上。连接只是观察窗口。

## Solution

裁决与代价见 [ADR-0072](../../../docs/adr/0072-turn-lifecycle-decoupled-from-connection.md)。

**不建表、不加列**：`ai_session_event` 就是我们的 transcript（ADR-0029 裁决三），字段对应关系
写在 ADR 里。本轮只改"连接与任务的关系"。

| 票 | 事 | 依赖 | 状态 |
| --- | --- | --- | --- |
| 01 | 客户端离开不中断任务，只有超时止损 | — | resolved |

## 不做什么

- **不建"轮事件表"**：ADR-0029 已判"两份真相"。要过程事件，`audit_event` 里有（带 `execution_id`），
  要消息，`ai_session_event` 里有。
- **不做 SSE 续传（`from` / `Last-Event-ID`）**：token 增量不落库，重放不了。硬做的两条路都更坏
  ——每个 token 写库（量级不对），或者"续上之后前面半句没了"。
- **不加 `running` 字段**：要从 sessionId 反查会话节点键（`conversationKeyOf` 需要 owner + channel +
  chatId，而回看接口只有 sessionId），成本高、只多显示一行。客户端用数据本身判断：
  最后一条是 user、没有对应 assistant，就是还没落定。
- **不重放/不补发**：断线期间产生的 token 增量永久丢失；能补的只有已落库的消息。
