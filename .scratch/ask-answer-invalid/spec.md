# 答复与提问的契约：拆不开 ≠ 没人答

Status: in_progress

## Problem Statement

`POST /api/chat/answer` 回 `204` 时，调用方无法区分"这句被当成答案用了"和"这句被当成没人答放了"。
多题答复要求按行答，行数对不上就落到 `no_answer`——模型因此拿到"没人回答"的指令，
按自己的判断继续；人这边看到的是"我答了，它没照做"。

## Solution

按 ADR-0074：

1. `Outcome` 增加 `INVALID`（带 note），`NO_ANSWER` 只留超时/被中止；
2. `answer()` 返回三态 `AnswerResult`；
3. HTTP：`MALFORMED` → `422` + `ProblemDetail`；
4. IM：`MALFORMED` → 回一句提示、仍算消费掉，不开新一轮；
5. 工具结果沿用 `status:"invalid"` 的形状（`AskUserTool#reject` 已有）。

## 票

| 票 | 事 | 依赖 | 状态 |
| --- | --- | --- | --- |
| 01 | 答复拆不开 → `invalid` + `422` + IM 提示（[票面](issues/01-malformed-answer.md)） | — | resolved |

## 不做什么

- 不引入 `answers: {id: [values]}`（OpenClaw 形状）：改两端契约，另开票；
- 不把问题条数 1–4 收到 1–3（那是 OpenClaw 的限制）；
- 不加"周期作业必须先问"（用户 2026-12-04 裁决不加）。
