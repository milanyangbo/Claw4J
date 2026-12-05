# 01 输入是单行、两张卡浮在内容上、窄屏挤死

**Status:** resolved

**裁决来源：** 无需 ADR：只改 `demo/index.html` 的布局与输入区，不动接口、不动事件。

## 问题

三件都是"看第一眼就觉得不是产品"的：

1. `<input id="text" type="text">` 是单行，按 Enter 直接 `send()`。对账那条指令要贴一段明细、
   要换行写"1. 客户说… 2. 客户说…"，单行根本装不下。
2. 提问卡与审批卡是 `position: fixed; bottom: 62px`。这个 62px 是当年 footer 还是 fixed 定位时的估值，
   而 footer 已经改成 `#chatpane` 里的普通行——窗口一矮，卡片要么悬在对话区中间，要么盖住输入框。
3. `#sidebar` 固定 `232px`，一条 `@media` 都没有。窗口窄到 700px 以下对话区被挤成一条缝。

## 做什么

1. **输入换成 `textarea`**：初始一行高，随内容长到最多 6 行；Enter 发送、Shift+Enter 换行。
   `footer` 底部对齐，长内容时按钮不被顶走。
2. **发送与停止合成一个按钮**：空闲时是"发送"（`primary`），跑起来变成"停止"。`run.started` 切过去，
   `run.finished` / `run.failed` / 快照回到 `idle` 切回来。点了停止之后到服务端确认之间显示"停止中…"并禁用。
3. **两张卡进流**：`#ask` / `#approve` 从 `body` 末尾挪进 `#chatpane`，放在 `footer` 之前，
   去掉 `position: fixed` 与 `bottom`；出现时用 `flex` 自然把对话区压上去。
4. **窄屏**：`@media (max-width: 760px)` 下侧栏收成 56px 只留图标位（或直接隐藏 + 顶部一个"会话"按钮），
   对话区占满。这一版选**隐藏侧栏 + 顶部按钮展开抽屉**，因为 56px 塞不下中文标题。
5. 空状态：没选会话时对话区居中显示一句"从左边选一条，或者点新建会话"，不是顶部一行灰字。

## 不做什么

- 不改 `send()` 的请求体：还是 `{text}`，多行内容原样带 `\n`。
- 不做富文本编辑、不做附件、不做 `/` 命令面板。
- 不做亮色主题。

## TDD 用例清单

**复核：** 2026-12-06 `node /tmp/uiprobe/ui.js`（本机 Chrome 实点）+ `node /tmp/uiprobe/live.js live-z1`

| 判什么行为 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| Shift+Enter 换行、Enter 发送 | 手跑 `node /tmp/uiprobe/product.js` 的输入段 | 按 Shift+Enter 也发出去了 | ✅ |
| 输入长文本时 `textarea` 长高，封顶 6 行 | 同上：塞 10 行文字看 `scrollHeight` | 高度不变，文字被裁 | ✅ |
| 跑起来时按钮变"停止"，结束后变回"发送" | 同上：发一句后连读按钮文案 | 一直是"发送"，跑的时候点它等于再发一条 | ✅ |
| 提问卡出现时不盖住输入框 | 同上：造一次提问，量提问卡（`id=ask`）底边与 `footer` 顶边 | 卡片底边压着输入框 | ✅ |
| 审批卡同上 | 同上：造一次审批 | 同上 | ✅ |
| 760px 宽时侧栏收起、对话区占满 | 同上：`setViewport({width:700})` 后量侧栏（`id=sidebar`）右边缘与菜单按钮（`id=menu`） | 侧栏还占 232px，对话区剩不到 400px | ✅ 700px 下侧栏右边缘是 0、菜单按钮是 `block`、点开后侧栏 `left=0` |

实跑数值：Shift+Enter 换行后 `value` 是两行且一条都没发出去；`textarea` 高度 37 → 58px；
两张卡的底边与 `footer` 顶边同为 781（`position` 已是 `static`，不再 `fixed`）。
