# 02 正文是原文、工具一次调用占两行、新消息把人拽到底

**Status:** resolved

**裁决来源：** 无需 ADR：改页面渲染层与滚动，不动接口。引入两个前端库的理由在 `spec.md` 的对照表里。

## 问题

1. `.turn .body { white-space: pre-wrap; }`，模型输出的 Markdown 表格显示成原文竖线、清单显示成 `-` 开头。
   对账这一轮最后那版"能发回去的说明"本来排得挺好，在页面上看着像一堆符号。
2. `onTool()` 里 `tool.started` 与 `tool.finished` 都 `appendChild` 一个新行，`state.tools` 存了但从来没查过。
   一次 `Glob` 在页面上是两行：`Glob`、`Glob · 26ms`——看着像调了两次。
3. `addTurn()` 末尾无条件 `scrollIntoView({block:'end'})`。往上翻历史时来一条新消息，页面被拽到底部。
   流式正文也一样：`textContent +=` 之后没有任何跟随，长回答时得手动往下拉。

## 做什么

1. **Markdown 渲染**：`marked`（`static/demo/vendor/marked.min.js`）解析 → `DOMPurify` 消毒 →
   赋给 `.body` 的 `innerHTML`。用户消息也走同一条路（人也会贴 Markdown）。
   渲染失败（比如库没加载上）退回 `textContent`，不让一块内容整块消失。
   样式补齐 `table / pre / code / ul / ol / blockquote`，表格要横向可滚，代码块保留换行。
2. **工具行配对**：`onTool` 按"名字（去掉参数与耗时之后的那一段）"找已在跑的那一行；
   找到就更新它的 `.cost`，找不到才新建。同一行状态：`tool.started` 时灰色（在跑），
   `tool.finished` 时补耗时，失败加 `.failed`。`raw` 档的参数摘要附在名字后面。
3. **贴底才跟随**：判定 `main.scrollHeight - main.scrollTop - main.clientHeight < 40` 才算"贴底"。
   贴底时跟随，否则不跟随，并在右下角浮一个"↓ 有新内容"按钮，点了回底。
   切换会话时强制贴底。
4. **消息带时间**：`addTurn(role, text, at)` 的第三参来自 `TurnView.at`，显示成 `HH:MM`；
   实时追加的那条用当前时间。悬停显示完整时间。

## 不做什么

- 不做代码块的语法高亮（再引一个库不值当）。
- 不做"编辑已发出的消息"。
- 不做 Markdown 里的图片加载代理：`<img>` 直接由 DOMPurify 放行 `src`，但限制成 `https:` 与相对路径。

## TDD 用例清单

**复核：** 2026-12-06 `node /tmp/uiprobe/ui.js` + `node /tmp/uiprobe/ui2.js`（事件注入）

| 判什么行为 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 正文里的 Markdown 表格渲染成 `<table>` | 手跑 `/tmp/uiprobe/product.js` 的渲染段：发一句让它回一张表格 | `.body` 里是 `<table>` 以外的东西（原文竖线） | ✅ |
| `<script>` 与 `onerror` 属性被消毒掉 | 同上：喂一段带 `<img src=x onerror=alert(1)>` 的正文（走本地假数据，不靠模型） | `innerHTML` 里留着 `onerror` | ✅ |
| 一次工具调用只占一行 | 同上：看`.tools .row` 的数量与 `tool.started` 的次数 | 行数等于 started 与 finished 之和 | ✅ |
| 往上翻历史时不跟随新消息 | 同上：把 `main.scrollTop` 设到 0，再触发一条 `text.delta` | `scrollTop` 被拉到最底 | ✅ |
| 贴底时新内容自动跟随 | 同上：滚到最底后再来一条 | 不跟随，看不见新字 | ✅ |
| 历史消息显示时间 | 同上：看 `.turn .who` 里有没有 `HH:MM` | 只有"你 / 它" | ✅ 打开 `?chat=polish-mxajwp6q`，4 轮全带 `23:12` |

两条实测数字：注入两次工具调用后 `.tools .row` 是 **2**（不是 4），`started` 时 `running=true`、
`finished` 后同一行的名字换成带耗时那版；滚到顶再追加，`scrollTop` 仍是 0 且"有新内容"亮起，
点回底部再追加，`gap=0` 且按钮消失。

滚动那一条第一版验不出来，因为构造的填充文本是 Markdown 段落、没撑满视口（不可滚时
`sticky()` 恒真）。换成 `段落\n\n` 重复 90 次才验到——**判"跟随"之前得先有可滚的距离**。
