# 01 会话列表不说"这段话该发到哪"

**Status:** resolved

**裁决来源：** 无需 ADR。`SessionView` 加一个可空字段，属于向后兼容的响应扩展；解析规则集中在
一处，用的是拼 id 那一套的反向（`SessionKeys.PREFIX` 与 HTTP 通道的 `http:` 前缀）。

## 问题

`GET /api/sessions` 回的是 `{id, createdAt, lastActivityAt, title}`。要让页面"点一条接着聊"，
它得知道往哪个 `X-Claw4j-Chat-Id` 发。这个值藏在 id 里：

```
claw4j:user:d3:http:http:see2
             └owner┘ └channel┘└chatRef┘
```

`chatRef` 是 `HttpPrincipalResolver.chatId()` 拼的 `"http:" + 请求头里的值`，所以请求头要传的是
`see2`（去掉那一层 `http:`）。

前端自己拆这个串等于把键的拼法抄两份：`dm-scope`、通道名、前缀任何一处改了，页面上都会
"发到别的会话或者 404"，而且不会有错——只会聊出一段新的。

## 做什么

1. 新建 `SessionChatRefs`（`claw4j-channel/.../http/`），一个静态方法
   `chatIdOf(String sessionId, String owner)`：
   - 先按 `claw4j:user:<owner>:` 剥前缀（owner 从查询参数拿，不按冒号切——owner 里可能有冒号）；
   - 剩下的 peer 必须是 `<channel>:<chatRef>`，且 `channel` 是 `http`；
   - `chatRef` 以 `http:` 开头时去掉它，得到请求头该传的值；
   - 任何一步不成立就返回 null（`main` 聚合会话、非 HTTP 通道、定时任务、形状不认识）。
2. `SessionView` 加 `chat` 字段（可空）；`SessionView.of(summary, owner)` 带上 owner 以便剥前缀；
   `list()` 里把 owner 传进去。
3. 不新增端点，不加写操作——新建会话仍然不落行，第一条消息时才落库。

## 不做什么

- **不加 `POST /api/sessions`**：列表里出现"一条没有任何消息的会话"会让这个栏长期挂着一个空壳，
  而它什么时候算"建好了"没有答案。新建在页面侧只是一个还没用过的 chat 值。
- **不在 `Summary` 上加字段**：那是 domain 的只读契约，`chat` 是 HTTP 通道这一层的概念，
  别的通道（飞书、企微）没有这个值。放在 `SessionView` 上，边界正好。

## TDD 用例清单

**复核：** 2026-12-05 `./scripts/verify.sh`

**复核：** 2026-12-05 `./scripts/verify.sh` + `curl /api/sessions` 实看响应。

| 判什么行为 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| `per-channel-peer` 下的 id 能还原出请求头要传的值 | `SessionChatRefsTest#readsTheChatIdFromAPerChannelPeerSession` | 返回 null 或带着 `http:` 前缀（发出去会变成另一个会话） | ✅ |
| `dm-scope: main` 的 id 还原不出地址（只能看） | `SessionChatRefsTest#mainScopedSessionHasNoAddress` | 把 `main` 当成 chatId 发出去，聊出一段新会话 | ✅ |
| 非 http 通道（飞书等）同样不给地址 | `SessionChatRefsTest#otherChannelsHaveNoHttpAddress` | 拿 `feishu:xxx` 当 chatId 发 | ✅ |
| owner 里带冒号也剥得对 | `SessionChatRefsTest#ownerWithColonsIsStrippedCorrectly` | 按冒号切，把 owner 的一段当成 channel | ✅ |
| 不认识的形状一律 null | `SessionChatRefsTest#unknownShapesAreNull` | 猜一个地址发出去 | ✅ |
| 列表响应里带 `chat` | 手跑：`curl '/api/sessions?limit=2'`，返回里是 `"chat":"web-20261205-cb6kho"` | 字段缺失（页面读不到） | ✅ |

未写进 `HttpEndpointsTest` 的那条改成了手跑：那个文件已经到「一个文件 26 个用例」的上限，
再往里塞等于把闸门的数往上抬——解析本身由 `SessionChatRefsTest` 钉住，接口字段用手跑看一次就够。
