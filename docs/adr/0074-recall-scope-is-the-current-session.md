# ADR-0074：会话召回只认当前会话，删掉可见性开关

**日期**：2026-12-06
**状态**：accepted

## 背景

`recall_session` 能看到哪些会话，由 `claw4j.tools.sessions.visibility` 四档决定，默认 `all`，
照 OpenClaw 的 `tools.sessions.visibility` 抄来。落地时补了一条启动硬闸：`all` 且准入名单里多人
（或 `*`）时直接起不来（`SessionVisibilityGuard`）。

真用起来才发现四档在我们这里只有两个真实状态：

- `tree` 与 `self` 同行为——子 Agent 会话不落库；
- `agent` 与 `all` 同行为——只有一个 agent 命名空间；
- `all` 在单用户部署下等于"本人的多段会话"，在多人部署下被闸挡死。

也就是说：这个开关唯一可用的取值是"本段会话"，其余三个要么等价、要么起不来。

## 对照 OpenClaw（`docs.openclaw.ai`，2026-12-06 复查）

| 它 | 出处 | 我们改前 | 本轮 |
| --- | --- | --- | --- |
| `tools.sessions.visibility` 四档，默认 `all`（含别人的 transcript），文档提醒多角色部署收紧到 `self` | `gateway/config-tools/sessions-and-subagents`、`concepts/session-search` | 同四档、同默认，另加启动硬闸 | 删掉这个开关 |
| 它保留这个开关，是因为同时有多 agent、子 Agent 会话落库、多人共用一个 gateway 三种形态 | `concepts/multi-agent` | 三种都没有 | 没有可用取值 |
| 续聊靠 `sessionKey` 路由，不靠跨会话召回 | `session.dmScope` / `reference/session-management-compaction/schema` | `dm-scope` 默认 `main`，同一会话键共享历史 | 一致，不需要改 |

用户 2026-12-06 的判据一句话：**续聊只要用同一个 `sessionId` 就够了**，不需要"召回别处"。

## 裁决

### 一、删掉开关，行为固定为当前会话

删 `claw4j.tools.sessions.visibility` 键、`SessionVisibility`、`SessionVisibilityProperties`、
`SessionVisibilityGuard`。`recall_session` 保留，范围固定为当前会话。

### 二、跨会话查询一并删掉

`CrossSessionEvents` / `JdbcCrossSessionEvents` 是"一趟查完整个库、不按会话收窄"的实现，没有开关
之后没有调用者。留着就是死代码，而且它的形状是"默认允许跨用户"——哪天被人接上就是匿名入口。

### 三、旧键残留 → 启动失败

删掉一个键而部署里还配着它，默认行为是静默忽略，那正是"配了没生效"。所以旧键出现在配置里就
起不来，消息点名该键已删除、行为固定为当前会话。

### 四、工具描述写明范围

`recall_session` 的描述写死"只能看当前这一段"。模型照描述决定要不要调；不写清，它会反复试着
看别处，白花几轮。

## 代价

- **失去"上次那个客户怎么说的"**：单用户部署下，跨会话回忆本来是可用的。判定是这件事今天没有
  真实需求——侧栏选会话已经覆盖续聊，而 agent 主动回忆别段会话的能力没有调用方。
- 将来真出现这类需求，**按 owner 范围重开**（同一 `owner` 的全部会话），不是把 `all` 加回来。
  重开条件写在票 01 的「不做什么」里。

## 不做什么

- 不删 `recall_session` 工具：当前会话超出窗口时的回看仍需要它。
- 不动侧栏 `SessionQuery`：会话列表按 owner 过滤，不走这个开关。
- 不动 `dm-scope` 与 `SessionBoundaryCheck`：那条是"多人可及不许共用一个主会话"，另一件事。
- 不为"跨租户召回"写任何东西：现在没有租户（单部署 + 多用户，按 owner 行级隔离），
  别为一个不存在的边界写代码。
