# 0045 迁移基线重建：把「建了又删」并回最新版本

- Status: accepted
- Date: 2026-11-30
- 裁决：会话身份层那四张表从 V3 里直接不建，V7（删它们）一并删掉，后续脚本顺次补号；
  现行迁移集固定为 **V1–V8 连续**。所有环境按新基线重建一次。

## 修订（2026-12-01，第二次执行）

同一条裁决再走一次：V9（`consumed_by` 的列注释）并回 V5，V10（意图的三条索引：`lifecycle` 补
`last_fired_at`、`scope` 补 `status`、新增 `to_tsvector` 的 GIN）并回 V3，两个补丁脚本删掉。
**迁移集回到 V1–V8 连续**，所有环境再重建一次。

判断标准与上次一致：只并"读脚本看不出最终形状"的东西。上一轮并的是"建了又删"的表，
这一轮并的是"建了又改"的列注释与索引——两者都让读脚本的人得先建一遍再改一遍才知道现在长什么样。

代价也一样：本机开发库与验收库重建（重建前 `pg_dump` 备份），没有原地升级路径。
退场条件不变：一旦有环境不能重建，基线重建就不再正确。

## 背景

`db/migration` 里积了两种历史包袱，都不反映「现在的形状」：

1. **建了又删**。V3 建 8 张表，其中 `session_nodes` / `conversations` / `session_windows` /
   `session_conversations` 在 V7 被整批删掉（ADR-0026 / ADR-0029 修订，2026-11-25 票 01）。
   全新库上这四张是白跑的 DDL，读脚本的人要先建一遍再删一遍才知道最终长什么样。
2. **号不再连续**。开发库与验收库里跑的是**重编号之前**的一套脚本（`V5__rag` / `V6__run` /
   `V7__channel` / `V8__session_nodes` / `V9__drop_session_entry` / `V10__cancel_pending_approvals` /
   `V11__exec_allowlist` / `V12__approval_frozen_plan` / `V13__drop_schedule_owner_role`），
   而仓库现在是 V3–V9。库里 V10–V13 对应的文件已不存在，Flyway 校验必然报
   「applied migration not resolved」，带 `local` profile 起不来。

`BuildContractTest` 那条契约断言里早就写着「等下一次重建基线时并回 V3」，这次就是那一次。

## 裁决

| | 改成 |
| --- | --- |
| V3 | 只建最终保留的四张：`ai_session` / `ai_session_event` / `session_progress_cards` / `standing_intents` |
| V7（原删表补丁） | 删除 |
| V8 / V9 | 顺次补号为 V7 `tool_index` / V8 `tool_description` |
| 其它 | 内容一字未动（V4 rag、V5 run、V6 channel、示例插件 V1/V2） |

## 代价

- **开发库与验收库必须重建一次**，没有原地升级路径：历史里的版本号与校验和都对不上现在的脚本。
  2026-11-30 已备份开发库（`pg_dump`，804 KB）后整库重建；验收库按同样方式重建。
- **那四张表里的数据随表没了**：`conversations` 102 行、`session_conversations` / `session_nodes` /
  `session_windows` 各 118 行。它们本来就是 ADR-0026 / 0029 修订时判定「没有第二处可放、不做迁移」
  的那份数据，这次是同一裁决的延续，不是新增损失。
- 顺带清掉了库里两张已无脚本创建的表（`session_entry_snapshots` 0 行、`session_key_contract` 1 行）。

## 退场条件

什么时候这条裁决可以被推翻：**如果将来需要让已经上线的环境原地升级**（即不能重建），
那基线重建就不再是正确做法，应该退回「只加号更大的新文件、不改已提交的」——
届时这条 ADR 要改成 superseded，并说明是哪个部署约束把重建这条路堵死的。

## 顺带修掉的

开发库因为缺 `claw4j_tool.tool_description`（V9 在新库才建），每次启动都要把 16 个工具描述
重译一遍：一轮问答在 `gen_ai.*` 上会多出 9 次模型调用（成本会算进去）。重建后译文表存在，
实测第二轮起每轮只多 2 次（该轮自身 + 质量判分）。
