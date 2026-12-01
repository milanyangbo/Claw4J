# 02: 全局并发上限

**What to build:** 整机同时在跑的轮数有上限。位子拿不到就回同一句"现在有点忙"，不排队、不占坑。
`reply` / `stream` / `launch` 三条入口共用一道闸。

**裁决：** [ADR-0059](../../../docs/adr/0059-quota-and-concurrency-limits.md)

**Blocked by:** —

**Status:** resolved

## 做什么

- agent 新增 `turn/TurnSlots`：一个 `Semaphore`，`max <= 0` 表示不限（此时一次都不碰信号量）。
- 接线到 `ChatClientAgentPort` 的三条入口，**在 `ConversationLane` 之外**：先拿全局位、再进会话锁。
  反过来会让一群人在会话锁上排队时占满全局位，等于把"排队"变成"占坑"。
- 拒绝时：同步返回 `ConversationLane.BUSY_REPLY`（与"这段对话在跑"同一句），
  流式按约定发"一帧正文 + 一帧空文本"，定时任务返回同一句话。
- 拒绝计 `claw4j.turn.rejected{reason=concurrency}`。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 位子满了直接回"忙"，不进 lane | `TurnSlotsTest#fullSlotsAreRejectedWithoutWaiting` | 写成 `acquire`：请求卡在信号量上，而 lane 那边还以为没人来 | ✅ |
| 一轮结束位子必须还回去（异常路径也算） | `TurnSlotsTest#slotIsReleasedWhenTheWorkFails` | `release` 写在 try 里：抛异常的那一轮永久占一个位，跑够 N 次就全拒 | ✅ |
| 配 0 就是不限，且没有额外开销 | `TurnSlotsTest#unlimitedNeverBlocks` | 把 0 当成"一个都不许"，服务直接全忙 | ✅ |
| 同时在跑的数量看得见 | `TurnSlotsTest#inFlightFollowsEnterAndExit` | 没有计数：出问题时只能猜"是不是满过了" | ✅ |
| 并发抢位时恰好 N 个进得去 | `TurnSlotsTest#exactlyTheLimitGetsIn` | 用 `availablePermits() + 1` 之类的写法放行：多进去一个，上限就不成立 | ✅ |

## 没做的（有票才做）

- **集群级上限**：信号量是进程内的，多实例时实际是"每实例 N"。要集群级得基于账本表做租约
  （`for update` 或 advisory lock），每一轮多一次库交互——ADR 的退场条件里记了。
- **按通道分别限**：现在三条入口共用一个池。要分通道得先有"每个通道该占多少"的数据。
- **等待队列**：满了就拒绝，不排队。排队会把"过载"变成"超时"，而超时更难解释。

## 缺口与已知边界

- **`launch` 返回的是那句话而不是空**：空在 `TaskLauncher` 里的含义是"模型侧抛异常"，
  拿它表示"忙"会让调度那边把它们记成失败。这一条与本票之外的语义靠注释钉住。
- **默认不限**（库内 `0`）：这个数取决于部署的 CPU 与供应商配额。`application.yml` 里配了 `32`，
  与流式池的 `maxPoolSize` 同数——池已经允许 32 条在跑，信号量不该比它更松。

## 复核

复核：2026-12-01 `./mvnw -o clean verify` —— 13 个模块 BUILD SUCCESS；`claw4j-agent` 20 个测试文件、
单文件最多 26 个方法、行覆盖率 69.2%；`TurnSlotsTest` 5 条全过（含并发抢位那条）。
