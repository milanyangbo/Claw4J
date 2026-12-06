# 01 会话可见性四档，只有一个取值是对的

**Status:** draft

**裁决来源：** `docs/adr/0074-recall-scope-is-the-current-session.md`。2026-12-06 用户定
「去除 visibility 这个功能」；前置判断在同一轮对话里：**续聊靠同一个 sessionId 就够了**
（`dm-scope` 管路由），不需要"召回别处的会话"来补。

## 问题

`recall_session` 能看到哪些会话，由 `claw4j.tools.sessions.visibility` 四档决定。四档在我们这里的
实际取值空间：

| 档 | 今天的行为 | 真实状态 |
| --- | --- | --- |
| `self` | 只有当前这一段 | 可用 |
| `tree` | 同 `self`（子 Agent 会话不落库） | 与 `self` 无差别 |
| `agent` | 同 `all`（只有一个 agent 命名空间） | 与 `all` 无差别 |
| `all` | 整个库 | 单用户下等于"本人的多段会话"；多人可及由启动闸挡住 |

也就是说：**这个开关只有"本段会话"一个可用值，其余三个要么等价、要么被闸挡死。** 留一个
"要么是唯一安全的那个值、要么直接起不来"的开关，收益是零，成本是每个人都要读一遍四档说明。

一处自我更正（2026-12-06，同一轮对话）：我先前说"默认 `all` 就有跨用户召回风险"，**不准确**。
`SessionVisibilityGuard` 已经有硬闸——`all` 且准入名单里多人（或 `*`）时直接起不来。准确的说法是：
这个开关在多人部署里根本打不开，在单人部署里与"本人的会话"范围没区别。

## 做什么

1. 删 `claw4j.tools.sessions.visibility` 键、`SessionVisibility`、`SessionVisibilityProperties`、
   `SessionVisibilityGuard`；
2. 删跨会话查询：`CrossSessionEvents` / `JdbcCrossSessionEvents`（它们本来就是"一趟查完整个库"，
   没有 owner 条件）；
3. `SessionRecallScope` 收成一种行为：只认当前会话；归属校验始终核 `sessionId` 前缀（分支消失）；
4. `recall_session` 的工具描述写明"只能看当前这一段"——模型照描述决定要不要调，写清楚了才不会反复
   试着看别处、白花几轮；
5. **旧键残留 → 启动失败**，消息点名该键已删除、行为固定为当前会话。删掉一个键而部署里还配着它，
   默认行为是静默忽略——那正是"配了没生效"，按仓库口径不算一种状态；
6. 同步删掉 `application.yml` 里那段四档注释与键（`claw4j.tools.sessions.visibility`），
   以及 README 里"多角色部署必须配 `self`"那一句——机制没了，这句提醒就变成了误导。

## 不做什么

- **不删 `recall_session`**：当前会话超出窗口时的回看仍然要它，删的是"能看多远"这一档。
- **不动侧栏 `SessionQuery`**：列表按 owner 过滤，不走这个开关。
- **不做 owner 档**：2026-12-06 讨论过（同一 owner 的全部会话），当天否掉——续聊靠会话键，
  不需要跨会话召回。将来真出现"上次那个客户怎么说的"这类需求，按 **owner 范围**重开，
  不是把 `all` 加回来。
- **不动 `dm-scope` / `SessionBoundaryCheck`**：那条是"多人可及不许共用一个主会话"，另一件事。

## 对照 OpenClaw

| | 它 | 我们 | 差在哪 / 改哪边 |
| --- | --- | --- | --- |
| 机制 | `tools.sessions.visibility` 四档，默认 `all`，文档提醒多角色部署收紧到 `self` | 同样四档、同样默认，另加一条启动硬闸 | 它靠文档兜，我们靠闸兜；两边都没有"按 owner"的档 |
| 形态 | 同时有多 agent、子 Agent 会话落库、多人共用一个 gateway | 三种都没有 | 需要跨会话的形态不存在 |
| 结论 | 保留开关 | **删掉，固定当前会话** | 这是对它的刻意偏差；将来抬范围要重开一张票，默认取 `tree` 而不是 `all` |

## TDD 用例清单（未写实现，先列判据）

| 判什么行为 | 用例设想 | 先红的样子 |
| --- | --- | --- |
| 只认当前会话 | `SessionRecallScope` 新增用例：传另一段的 `sessionId` → 拒绝，且拒绝理由与"没找到"分开 | 仍然放行，查出别人的事件 |
| 工具描述写明范围 | 断言 `recall_session` 描述含"当前这一段" | 描述仍写着四档 |
| 旧键残留启动失败 | `BuildContractTest` 新增用例：`claw4j.tools.sessions.visibility=all` → 启动失败并点名该键 | 静默忽略，行为悄悄变了 |
| 跨会话查询不存在 | 编译期即证：`CrossSessionEvents` 及其实现删干净（无残留引用） | 类还在，没人调用，等着被接上 |

## 验收

1. `./scripts/verify.sh` 绿；
2. 两个会话 A / B，在 A 里问"B 里说过什么"：工具拒绝，库里没有跨会话命中；
3. 当前会话超过窗口时，`recall_session` 仍能翻到本段早期事件；
4. 在 yml 里塞回 `claw4j.tools.sessions.visibility: all`：启动失败，日志点名该键。
