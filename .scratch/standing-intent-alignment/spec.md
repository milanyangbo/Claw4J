Status: resolved

# 意图：遇到才提醒的那条规则

## Problem Statement

用户留一句「以后提到客户数，先问我签约数还是活跃数」，系统记住，等条件出现时提醒一次。
它与定时任务（到点做）是两档东西：这个按触发词命中。

已落地（票 02，ADR-0036），本轮只做两件与 OpenClaw 的收口：

1. **索引少列**。它的 `idx_standing_intents_lifecycle` 是 `(status, expires_at, last_fired_at)`，
   我们是 `(status, expires_at)`；它的 `idx_standing_intents_scope` 是 `(status, channel_scope, sender_scope)`，
   我们是 `(owner, channel_scope, sender_scope)`。
2. **注入上限放宽**。它 `INTENT_INJECTION_MAX_COUNT = 3`、`INTENT_INJECTION_MAX_CHARS = 1200`；
   我们只有 600 字、没有条数上限。

`trigger_embedding` 不动：它在 OpenClaw 四个源文件里引用为 0（死列），我们也保持建列不写。

## Solution

见 `issues/01-align-index-and-injection.md`。

## 票

| 票 | 状态 | 一句话 |
| --- | --- | --- |
| 01 | resolved | 索引补齐、注入按 3 条 / 1200 字，embedding 列仍不启用 |
