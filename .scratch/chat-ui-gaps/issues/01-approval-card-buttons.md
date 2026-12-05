# 01 审批卡只有一行字，"批准"要另开终端敲 curl

**Status:** resolved

**裁决来源：** 无需 ADR：接口与判决逻辑都已在（`GET /api/approvals?chat=`、`POST /api/approvals/{id}`，
`Approvals#decide` 里已经管着名单、自批拦截、过期与重复点击），这一票只把页面接上去。

## 问题

`approval.pending` 事件的正文只有 `Bash · 等你批` 这一句，页面拿它往工具列表里加一行就完了：
没有编号、没有按钮。要真的批，得去库里查 id 再敲 `curl`——这一步在演示里等于"这个能力没法
从界面上用"。

## 做什么

1. 收到 `approval.pending` 时拉一次 `GET /api/approvals?chat=<会话>`，拿到 `id`、`toolName`、
   `argsSummary`、`allowAlways`；
2. 在输入框上方画一张审批卡：工具名与参数摘要、三个按钮（批准 / 以后都放行 / 拒绝）、
   一行"理由"（拒绝时回灌给模型）、一行"批准人"；
3. 点了就 `POST /api/approvals/{id}`，把 `verdict` 与 `detail` 显示在卡片上：`200` 收起卡片，
   `403` 说明"不是审批人 / 不能批自己发起的"，`409` 说明"已经批过或过期"并刷新列表；
4. **批准人是页面上填的**，不是当前对话的人：后端按 `X-Claw4j-User` 认人，发起人自己批自己会被
   `SELF_APPROVAL` 拦下——演示里必须能表现这一条，所以这一栏不能默认成当前用户。

## 不做什么

- 不做"以后都放行"的持久化语义（那是 `Approvals#decide` 的 `always`，已经支持，页面只是传上去）；
- 不做审批列表页：这一卡只管"这段对话里刚挂起的那一条"。

## TDD 用例清单

| 判什么行为 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 页面要调的那三个接口行为不变（列待批 / 批准 / 拒绝） | `HttpEndpointsTest#pendingRequestsAreListedForOneChat`、`HttpEndpointsTest#approvingReportsTheVerdictAndWhoDidIt`、`HttpEndpointsTest#denyingCarriesTheReasonIntoTheDecision` | 接口不存在或字段对不上 | ✅ |
| 自批与越权仍被挡住 | `HttpEndpointsTest#approvalFailuresMapToDistinguishableStatusCodes` | 403/409 混成 200 | ✅ |
| 卡片上的三个按钮真的出现 | 手跑：浏览器打开 `?chat=demo1&user=d3`，跑一局触发 `bash register.sh` 待批 | 只有一行"等你批"、无按钮 | ✅ |
| 点"批准"后该条 `granted`、卡片收起、那一轮继续跑 | 手跑：点批准后 `select status,decision from claw4j_run.approval_request order by requested_at desc limit 1` | 仍是 `pending` | ✅ |
| 点"拒绝"时理由进了决定、回灌给模型 | 手跑：拒绝时填理由，看 `approval_request.reason` 与续跑那一轮的答复 | 理由丢失或模型自己编 | ✅ |
| 以发起人身份点批准被拦（403 文案可读） | 手跑：把"批准人"改成当前用户再点 | 静默成功 | ✅ |

## 复核：2026-12-05 node /tmp/uiprobe/run2.js（本机 Chrome 实点）

20:5x 用本机 Chrome（puppeteer-core 驱动，`?chat=ui8/9/11/12&user=d3`）实点四个来回：

- `ui8`：审批卡出现，正文 `Bash · 等你批`、参数摘要、`发起人 d3`，按钮 `[批准, 以后都放行, 拒绝]`，
  批准人一栏按 `?approver=ethan` 预填；
- `ui9`：批准人改 `d3` 点批准 → `403`，卡片显示
  `不是审批人，或者不能批自己发起的这次调用（403）：你不在审批人名单里（claw4j.approval.approvers）`，
  库里仍是 `pending / -`；换 `ethan` 再点 → 卡片变 `Bash · 已批准`，库里 `allowed / allow-once`；
- `ui12`：填理由点拒绝 → `{"verdict":"denied", ...}`，8 秒后卡片变 `Bash · 已拒绝`，
  库里 `denied / deny / 演示拒绝`。

（决策接口是同步的：拒绝要让那一轮接着跑，所以按钮要等几秒才变色，这段时间按钮被禁用。）
