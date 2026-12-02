# 05: visibility=all 而多人可及 → 启动失败

**What to build:** `claw4j.tools.sessions.visibility=all`（默认）且准入名单里有多个人（或含 `*`）时，
进程起不来。现在只有一条 INFO：`recall_session` 能召回别人的会话内容，而 `dm-scope` 那侧同类风险
是硬失败（ADR-0032）——两处形状不一致。

**裁决：** [ADR-0066](../../../docs/adr/0066-config-fail-fast-and-usable-defaults.md)

**Blocked by:** —

**Status:** resolved

## 做什么

1. **复用 `SessionBoundaryCheck` 已经算好的并集**（所有已启用通道准入名单的并集，`*` 按人数未知算）：
   在同一个类里加一条判定，或在它旁边新建 `SessionVisibilityCheck`，判据一致、消息风格一致。
2. **失败消息**要点名 `claw4j.tools.sessions.visibility`、当前值、名单里有谁，并给三档收紧建议
   （`self` / `tree` / `agent`），照 `SessionBoundaryCheck#verify` 的写法。
3. `application.yml` 里 `tools.sessions.visibility` 的注释要改：删掉「多用户部署必须配 self」这种
   靠人记的句子，改成「多人可及而这里是 all 会起不来」。
4. `SessionMemoryConfiguration` 里那条 INFO 保留（它说的是「现在的范围是什么」，与启动校验不重复）。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 多人可及 + all → 抛 | `SessionVisibilityGuardTest#refusesAllWhenMultiplePeopleAreAdmitted` | 现在只有 INFO，不抛 | ✅ |
| 准入名单含 `*` + all → 抛 | `SessionVisibilityGuardTest#refusesAllWhenAdmissionIsWildcard` | 同上 | ✅ |
| 一个人 + all → 不抛（默认单机部署照常起） | `SessionVisibilityGuardTest#allowsAllForASingleUser` | 现在也不抛，这条是**守** | ✅ |
| 多人 + self → 不抛 | `SessionVisibilityGuardTest#allowsSelfForManyUsers` | 同上，守 | ✅ |

复核：待跑

## 缺口

- **只读账号这一层不在判据里**：注释里说的是「只读身份能召回别人的会话」，而本仓库还没有
  角色区分（ADR-0030 把角色下线了）。所以这里按「人多人少」判，比按角色判粗一档。
- **定时任务与子 Agent 的召回也走这个开关**，但它们不经过准入名单；本票只管通道入口。
