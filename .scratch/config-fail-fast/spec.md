Status: resolved

# 配置的三种归宿：缺前置条件就起不来，默认值取能用的那个

## Problem Statement

拿 `application.yml` 逐条对 AGENTS.md「配置项：宁可起不来」那七条，七处不满足，共同形状是
**能启动、日志不报错、能力静默不在**：

- 三个开关打开了却不校验前置条件：`approval.required-tools` 非空而没人能批（标了审批的工具永远
  批不了）、通道凭据半配（整块不装配且一句日志都没有）、`persistence.enabled=true` 而库里没有表
  （第一条 SQL 才炸）。
- 四个缺省值取的是最省事的那侧：`exec.mode=full`（任意命令不审批）、`tools.profile=full`（模型能
  看见 Bash 与写文件）、`quota.tokens-per-user-per-day=0`（不限）、`sessions.visibility=all`
  （能召回别人的会话，而 `dm-scope` 同类风险是硬失败）。
- 另有七项能力**整体默认关**：观测、Langfuse、提示词存档、知识库、文件写入、提权、沙箱。
  它们各自有"要外部依赖"的理由，但结果一样——部署少了一块能力，从外面看不出来。

## Solution

裁决与代价见 ADR-0066（校验取窄判据、失败在启动时）与 ADR-0067（默认全开）：**能力默认在，
缺依赖就起不来。**

| 票 | 事 | 依赖 | 状态 |
| --- | --- | --- | --- |
| 01 | 有人要用审批却没审批人 → 启动失败；删掉那条无条件 WARN | — | resolved |
| 02 | 通道凭据半配 → 启动失败并点名缺哪个键 | — | resolved |
| 03 | `persistence.enabled=true` 但表不在 → 启动失败 | — | resolved |
| 04 | 三处默认值改到能用的一侧：exec.mode / profile / quota | — | resolved |
| 05 | `visibility=all` 而多人可及 → 启动失败（复用 dm-scope 的并集判据） | — | resolved |
| 06 | 观测两个开关默认开（`endpoint` 默认 4318）——覆盖 ADR-0064 的"全局关" | — | resolved |
| 07 | 提示词存档与文件写入默认开——覆盖 ADR-0063 裁决 3 | — | resolved |
| 08 | 知识库默认开，目录 `examples/knowledge` | — | resolved |
| 09 | 提权默认开，`allow-from` 的 `*` 变成显式通配（现在不认） | — | resolved |
| 10 | 沙箱默认 `on` | — | resolved |

## 不做什么

- **不把 `pinned` / `tools.allow` 里写错的名字改成启动失败**：同一份 yml 跨部署用，工具是条件装配
  的，名字写错大多意味着「这个部署没装它」，硬失败会把合理的配置变成起不来。
- **不动 `sandbox.workspace-access` 的"配了不生效"**：那要改库的挂载方式，单独一张票。
- **不给 `elevated` 加二次确认**：`ttl: 30m` 是现有的唯一兜底，要不要再加一句确认是产品决定。
