# 会话：进页面不自动建，左边一栏选历史，点进去能接着聊

Status: resolved

上一版（`chat-ui-polish/01`）是"进来就生成一个会话"，方向反了：用户要的是**自己新建**、
左边能看见历史、点一条能接着聊。这是常规 agent 的形态，不是一进页面就被塞一条。

| 票 | 问题 | 落点 | 状态 |
| --- | --- | --- | --- |
| 01 | 会话列表只说"有这一条"，不说"这段话该发到哪" | `SessionView` 加 `chat`，由后端从会话 id 按已有规则还原（`claw4j:user:<owner>:http:<chatRef>`）；还原不出来（`main` 聚合会话、别的通道、定时任务）给 null | resolved |
| 02 | 页面没有"新建"，也没有栏；一进来就在别人会话上 | 左栏：新建按钮 + 历史列表；未选会话时输入框禁用；选中只读会话时也禁用并说明原因 | resolved |

## 为什么后端要动

"点一条历史接着聊"要求页面知道这条会话对应哪个 `X-Claw4j-Chat-Id`。现在的
`SessionView(id, createdAt, lastActivityAt, title)` 里没有这项，而 id 是
`claw4j:user:<owner>:<channel>:<chatRef>`，`chatRef` 又是 `http:<chatId>`——
前端自己拆这个字符串等于把"键怎么拼"抄成两份，改一处就静默错一处。

所以由后端还原一次，前端只拿结果。规则里有一档确实**没有**可续聊的地址：
`dm-scope: main` 时 peer 段是 `main`（一个人的所有私聊本就是同一段），
以及非 HTTP 通道与定时任务——这些一律返回 null，页面据此把输入框关掉，而不是猜一个地址发出去。
