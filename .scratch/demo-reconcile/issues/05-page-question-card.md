**Status:** ready-for-agent

# 演示页：把提问卡做进页面

**裁决：** 无需 ADR：只改静态页，不动接口。回答走已有的 `POST /api/chat/answer`。

## Problem Statement

`AskUserQuestionTool` 停下来之后，页面上只看到状态条停在"正在做"，问题本身看不到，回答要开一个终端
`curl POST /api/chat/answer`。演示这一步时，人得在浏览器和终端之间来回切——"它停下来问我"这件事
在屏幕上没有发生。

`GET /api/chat/questions` 已经有了（`HttpChatController` 第 189 行），页面没用它。

## Solution

`claw4j-app/src/main/resources/static/demo/index.html`：

1. 每 2 秒轮询 `GET /api/chat/questions`；返回的 `questions` 不为空、且与上次不同时渲染卡片。
2. 卡片是**一道题一行**：标题、问题、选项按钮、自由输入框。点选项把该题的答案填进输入框，仍可改。
3. 底部一个「回复」按钮：把每题答案**按题序逐行**拼成一个 `text`，`POST /api/chat/answer`。
   这是协议要求（ADR-0074：拆不开就是 `invalid`），不是界面偏好——所以界面上按题分行收集，
   不给"一句话答完"的入口。
4. 回 `204` 收起卡片；回 `422` 把 `ProblemDetail` 的 `detail` 原样显示在卡片上，不清空输入。
5. `approval.pending` 事件到达时，工具行标黄并写「等你批」——**没有按钮**，原因见缺口。

## TDD 用例清单

页面没有测试框架，判据是手工步骤：

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 有提问时出卡片 | 起应用 → 发一句会触发提问的话 → 页面出现卡片 | 只有状态条停住，页面没卡片 | ❌ |
| 三题按三行提交，回 204 | 三题各填一句 → 点回复 → 网络面板见 `204` | 拼成一行，回 `422` | ❌ |
| 拆不开时把 422 的说明显示出来 | 只填一行点回复 | 卡片直接消失，人不知道哪错了 | ❌ |
| 答完卡片收起、流继续 | 回 204 后观察后续 `text.delta` 与工具行 | 卡片留在原地，后续事件不渲染 | ❌ |
| 待批时工具行标黄 | 触发审批 → 工具行变黄并写「等你批」 | 与普通行一样 | ❌ |

复核：待填。

## 缺口

- **审批卡没有按钮**。`approval.pending` 事件的 `text` 只有「Bash · 等你批」，不带审批编号；
  `GET /api/approvals/{id}` 需要编号，而 `Approvals` 端口没有"列待批"的方法。要做按钮得先给端口
  加一个 `pending(...)` 查询，那是改公开契约，另开票。现在批准走
  `POST /api/approvals/{id}`，编号从 `claw4j_run.approval_request` 或服务端日志里取。
- 轮询间隔 2 秒是拍的不是量的：提问出现到卡片出现最多慢 2 秒。要更快得让后端发 `question.pending`
  事件，属于 SSE 事件类型的扩充，另开票。
