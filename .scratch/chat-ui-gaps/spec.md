# 聊天页面的两个缺口：审批卡没有按钮、提问只能靠轮询

Status: resolved

页面 `claw4j-app/src/main/resources/static/demo/index.html` 是这一套能力的观察窗口，它现在有两处
"看得到、点不了"和"有东西了，但要靠猜"：

- 审批停在等人那一步时，页面只显示一行 `Bash · 等你批`，真正的批准要另开终端敲 `curl`；
- 提问卡每 2 秒无条件问一次 `GET /api/chat/questions`，跟"有没有题、这一轮在不在跑"都无关，
  空闲会话也一直在打，日志里那条 `http get /api/chat/questions` 的 span 就是它的回声。

第二件事的根子在服务端：`TurnEvent` 里有 `approval.pending`，却没有"有题待答"这一类，页面
无从被通知，只能反复去问。

| 票 | 问题 | 落点 | 状态 |
| --- | --- | --- | --- |
| 01 | 审批卡只有一行字，批准要敲 `curl` | 页面调已经有的 `GET /api/approvals?chat=` 与 `POST /api/approvals/{id}`，把三个按钮画出来 | resolved |
| 02 | 提问只能轮询，空闲也在打接口 | 服务端补 `question.pending` 事件（走既有 `TurnEventSink`），页面删掉定时轮询、改成按事件拉一次 | resolved |

两票都只动"观察窗口"这一层：判决、名单、自批拦截、答复格式校验全在后端，且都已经有用例钉着，
页面只是把它们露出来。因此没有新增契约，也不需要新 ADR（理由写在各票的「裁决来源」里）。
