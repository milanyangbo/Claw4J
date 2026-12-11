# 01 点了批准，状态条却报"3 分钟没有动静"

**Status:** resolved

**裁决来源：** 无需 ADR。只在页面状态机里补一笔"本地动作也推进时间"的记账，不碰事件流、不碰落库、不碰用户可见的文案口径。

## 问题

审查报告 `../2026-12-11-delegate-review.md` 的中级发现。`state.lastEventAt` 只在 `handle(event)` 里更新（约 999 行）——只有 SSE 事件进来才算"有过动静"。

把"等你批 / 等你答"推回"继续跑"的都是**本地动作**：`decide()` 的审批回包（885 行）、`clearWaitingStatus()`（322 行）、`questionExpired()`（632 行）、`approvalsExpired()`（641 行）。它们调 `setStatus('running', ...)`，但不更新 `lastEventAt`。`stalled()` 只对当前文案是"等你批 / 等你答"免疫；文案一变成"已批准，继续跑"或"继续跑"，免疫失效，计时起点却还是几分钟前那条 SSE 事件。

于是用户在审批卡上停留超过 60 秒再点批准，点下去的那一刻状态条显示"已批准，继续跑 · 已经 3 分 0 秒没有动静"——恰好在他让流程继续时报卡住。关掉提问卡、审批超时同理。

这一轮改动的本意是把"在算"和"卡住"分开，这条 bug 正好把它说反了。

## 做什么

- 加一个 `noteLocalAction()`：把 `state.lastEventAt` 置为当前时间。名字说明白它是"本地动作"而非"收到事件"。
- 四处本地动作在切回 running 前调它：`decide()` 成功回包、`clearWaitingStatus()`、`questionExpired()`、`approvalsExpired()`。
- 保留 `questionExpired` / `approvalsExpired` 原有的 `if (state.running)` 守卫与 `firstTime` 去重，不动它们的可见文案。

## 不做什么

- 不在 `setStatus` 里统一刷 `lastEventAt`：流式每一帧都走 `setStatus`，那样会把停滞检测整个废掉，真卡住也看不出来。
- 不碰 `stalled()` 的免疫判据与 `STALL_MS`，不动事件流与审计。
- 不给前端引入测试框架或 `package.json`（会改变交付形态）；回归用 node 脚本从 `index.html` 抽取真函数验证。

## TDD 用例清单

| 判什么行为 | 用例名 | 先红的样子 | 结果 |
| --- | --- | --- | --- |
| 本地动作推进后不报假停滞 | `scripts/test-demo-phase.mjs`（node 脚本，从 index.html 抽真函数跑） | 把 `noteLocalAction()` 的实现换成空操作，第 2 条断言立刻红 | ✅ |
| 等人文案仍然免疫停滞 | 同上，第 1 条断言 | 把 `stalled()` 里对"等你批 / 等你答"的免疫删掉，红 | ✅ |
| 真·长时间无事件仍要报停滞 | 同上，第 3 条断言 | 把 `stalled()` 改成恒 false，红 | ✅ |
| 四处本地动作都记了这笔账 | 同上，静态检查四个函数名内的调用 | 删掉 `clearWaitingStatus` 里的 `noteLocalAction()`，红 | ✅ |

前端没有 JS 测试框架，用例名不是 Java 类，闸脚本按约定跳过；改由脚本本身承担"先红后绿"的证据，复核记录见下。

复核：2026-12-11 `node scripts/test-demo-phase.mjs`（8 条全绿；改 `noteLocalAction` 为空操作、删 `stalled` 免疫、删任一处调用分别验证过红）。四处调用点逐个核对过：`clearWaitingStatus`、`questionExpired`、`approvalsExpired`、`decide` 成功回包。
