# 03: 演示页 `/demo/`：历史 + 订阅 + 重连 + 工具卡片

**What to build:** 一个单文件页，`claw4j-app/src/main/resources/static/demo/index.html`，起应用后
`http://localhost:8080/demo/` 直接打开。它做的事就三件：读历史、订阅事件、把工具调用显示成卡片。
**刷新之后自己接回去**，这是这张票的验收重点。

**裁决：** [ADR-0073](../../../docs/adr/0073-session-event-stream.md) 裁决一（提交与观察分开）；
工具卡片的聚合照 Control UI 的 `Worked for …`

**Blocked by:** 01（已 resolved），02

**Status:** in_progress

## 做什么

1. **打开即恢复**：`GET /api/sessions/{id}/messages` 渲染历史（**先只要最后 30 条**，我们还没有 cursor 分页）；
   再 `EventSource('/api/chat/events?chatId=…')`，第一条 `run.snapshot` 决定顶部状态条。
2. **状态条是三态 + 计时**（照 Control UI 的 working indicator）：`执行中` / `启动中` / `等你批`，
   各自有自己的计时；首个 `text.delta` 或首个 `tool.started` **替换**启动态。空闲时不显示计时。
3. **文本按 run 聚合**：`text.delta` 追加到当前气泡；`run.finished` 收尾。刷新之后再连上，
   新的 delta 开一个新气泡（前面丢掉的文本不补，这一点在页面上明说一句："这一轮的前半段在你刷新前已经流过去了"）。
4. **工具卡片按连成一组**（照 Control UI）：连续的工具调用收进同一个可展开的日志，跑完折叠成
   `Worked for 2m 3s · 2 failed`，展开能看到逐条工具名与耗时。**不逐条刷屏**——一次长任务上百次调用。
5. **`approval.pending`**：状态条切成"等你批"，给一个跳 `/api/approvals/{id}` 的链接。
6. **断线重连**：`EventSource` 自带重连，页面只在 `onerror` 时把状态条改成"重连中"，
   重连成功后靠 `run.snapshot` 自动对齐，**不要自己写重试循环**；**也不重放提交动作**。
7. **提交框**：调 `POST /api/chat/send`，拿到 202 就显示"已提交"，不阻塞输入；旁边一个"停"，
   调 `POST /api/chat/abort`，404 时提示"这一轮已经结束了"。

## 已经做了（2026-12-04）

`claw4j-app/src/main/resources/static/demo/index.html`，起应用后打开
`http://localhost:8080/demo/index.html`（**不能省 `index.html`**：Spring Boot 的欢迎页只认
静态资源根目录，`/demo/` 这种子目录不会自动找 index）：

- 会话选择 + 历史（`/api/sessions`、`/api/sessions/{id}/messages?limit=30`）；
- 提交走 `/api/chat/send`，202 即回；"停"走 `/api/chat/abort`，404 时提示"这一轮已经结束了"；
- 订阅走 `fetch` 手写 SSE（**EventSource 带不了请求头**，身份在 `X-Claw4j-User` / `X-Claw4j-Chat-Id` 里），
  断了自己隔 1.5 秒重连，重连后靠 `run.snapshot` 对齐；
- 状态条三态 + 计时；文本增量追加到同一个气泡；`run.finished` 之后重读历史（落定的那条以库为准）；
- 工具卡片已经预留了 `tool.started` / `tool.finished` 分支与"合并成一组 + 收起"的骨架，等票 02 发事件。

## 还差

- 工具事件真的发出来（票 02）；
- `approval.pending` 那一档状态（票 02 一起做）。

## 复核（2026-12-04，冒烟，不是全场景）

- 空闲订阅：`curl -N /api/chat/events` 第一条就是 `run.snapshot / idle`；
- 真跑一轮（真模型）：`/send` 回 202，事件流从 `run.started` 到 60 条 `text.delta` 再到
  `run.finished`（带 `executionId`），`seq` 连续；
- 没在跑时 `POST /api/chat/abort` 回 404；
- `/demo/index.html` 200（`/demo/` 404，见上）。

## TDD 用例清单（这一张改的是静态页，没有单测，判据靠手工走）

| 判什么 | 怎么走 | 算通过的样子 |
| --- | --- | --- |
| 长任务过程可见 | 起一个多工具的长任务 | 卡片一个个出现，字在动，状态条跟着变 |
| 中途刷新 | 跑到一半 F5 | 历史还在、状态条显示仍在跑、之后的新增量继续出现 |
| 断网 | 拔网线 30 秒再插回 | 状态条"重连中"→ 自动恢复，任务没死（审计里这一轮仍然 `succeeded`） |
| 换标签页 | 另开一个标签打开同一会话 | 两边看到同一份事件 |

## 风险与前置

- **`/demo/` 是演示件，不是产品 UI**：不引框架、不打包、单文件。它要证明的是"后端能支撑"，
  不是前端工程。
- **`chatId` 从哪来**：页面用固定 `demo` + 随机后缀？先写死一个（`?chat=demo`），
  与 curl 演示同口径，免得"页面上的会话和命令行不是同一个"。
