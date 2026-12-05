# 05 会话改不了名、删不掉

**Status:** resolved

**裁决来源：** 不改 ADR-0029（`SessionQuery` 仍是只读入口）：新增一个写用的 port，只读那一层一个字不动。

**照 OpenClaw 什么**：Control UI 的会话菜单里有 Rename 与 Delete。Rename 是行内对话框、
Enter 保存、**前端乐观更新、失败回滚**；Delete 有确认框，文案明说"不可撤销"，
服务端走网关的 `sessions.delete`，删的是真数据、没有回收站。这两条都照。

## 问题

侧栏标题是"首条用户消息截断 40 字"（`JdbcSessionQuery#titleOf`），改不了；会话也没有删除入口。
聊过几轮之后侧栏就是一堆"客户把 11 月的对账单退回来了，说我们比他们多算了 4 单…"，
分不清哪条是哪条。

## 做什么

1. **标题存在会话的 metadata 里**（键 `claw4j.title`）。选 metadata 的理由：框架的
   `Session` 本来就把"归属""标签"这类调用方的东西放在 metadata（`SessionAttributes` 的
   owner 就在这），这是它的设计用途；另开一张表等于给同一份身份造第二处。
   `summarize()` 改成"metadata 里有 `claw4j.title` 就用它，没有就用首条消息派生"。
2. **新增 `SessionAdmin` port（`claw4j-core`）**：`rename(owner, sessionId, title)` 与
   `remove(owner, sessionId)` 两个方法，返回 `boolean`（没找到 / 不是你的，都回 false，
   与 `conversation` 同一口径：不告诉调用方"这个 id 存在"）。
   实现放 `claw4j-agent`，走框架的 `SessionService`：rename = `findById` → 带新 metadata
   `save`（upsert）；remove = 框架的 `delete(sessionId)`（现成能力，不自己写 SQL）。
3. **HTTP**：`PATCH /api/sessions/{id}` 收 `{"title": "..."}`（1–80 字，空串拒绝）；
   `DELETE /api/sessions/{id}`。都是 204，没找到 404，认人失败 401——与既有端点同口径。
4. **页面**：会话行悬停出 `···` 菜单（重命名 / 删除）。重命名是行内输入框，Enter 保存、Esc 取消，
   保存时先改界面（乐观）再发请求，失败回滚并提示。删除弹 `confirm()`，文案写明"不可撤销"，
   成功就从列表里去掉；删的是当前会话时清空对话区并禁用输入框。

## TDD 用例清单

**复核：** 2026-12-06 `SessionMetadataTest`（3 条）+ `SessionAdminEndpointTest`（6 条）+ `node /tmp/uiprobe/ui.js`（改名、删除两段实点）+ 手跑 PATCH 后跑一整轮。

| 判什么行为 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 换标题时不丢其余 metadata（丢了 owner，这条会话就从所有人的列表消失） | `SessionMetadataTest#withTitleKeepsTheOtherEntries` | 只放 title，`owner` 被 `save` 替换掉 | ✅ |
| 空标题 / 超 80 字 400，一次都不往下传 | `SessionAdminEndpointTest#blankTitleIsRejected`、`#titleLengthIsCheckedAtTheBoundary` | 空名字被存进去；81 字也被接受 | ✅ |
| 不是自己的会话回 404，与不存在同一个答案 | `SessionAdminEndpointTest#renameOfSomeoneElsesSessionIsNotFound` | 200，改到了别人的 | ✅ |
| 没装配写入口时两个端点仍在（404） | `SessionAdminEndpointTest#withoutAnAdminTheEndpointsStillAnswer` | 端点消失（404 路由不存在），或 500 | ✅ |
| 页面上改名：列表立刻变，刷新后还在 | 手跑 `ui.js` 的 L 段 | 名字没变，或刷新后回到派生标题 | ✅ 改成"改过的名字 · 十二月"，重新打开页面仍是它 |
| 页面上删除：确认后从列表消失，库里 404 | 手跑 `ui.js` 的 M 段 | 列表还在，或者删了别人的 | ✅ 行消失；`/messages` 回 404 |
| 改名后**再跑一整轮**，标题不被框架覆写 | 手跑：PATCH 之后发一句，等这一轮结束再查列表 | 标题回到首条消息派生的那个 | ✅ 仍是"十一月对账 · 已改名"；库里 metadata 是 `{"claw4j.title":"…","owner":"d3"}` |

## 风险与验法

**风险**：框架在某一轮结束时若整体覆写 `ai_session.metadata`，`claw4j.title` 会被冲掉。
`appendEvent` 只写事件表、不碰 metadata，但 `save(session)` 会写。这条不是推断出来的，
是改完名再跑一整轮之后去库里看的那一格（见上表最后一行）。

## 不做什么

- 不做 Pin（固定到顶部）：OpenClaw 把 pin 存在 localStorage，是纯前端的东西，
  与这一票的"会话身份"无关，要做另开。
- 不做软删/回收站：OpenClaw 明确说删除不可撤销、没有回收站，照它。
- 不做批量删除、不做重命名历史。
