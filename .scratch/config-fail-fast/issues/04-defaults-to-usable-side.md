# 04: 三处默认值改到能用的那一侧

**What to build:** `tools.exec.mode` 默认 `full` → `ask`；`tools.profile` 默认 `full` → `messaging`；
`quota.tokens-per-user-per-day` 默认 `0` → `200000`。三个都是「配了等于没配」的反面：
`full` 让审批设施在默认部署里一次都不生效，`0` 让额度这一层默认不存在。

**裁决：** [ADR-0066](../../../docs/adr/0066-config-fail-fast-and-usable-defaults.md)

**Blocked by:** —

**Status:** resolved

## 做什么

1. `application.yml` 改三行默认值，**每行旁边写清怎么改回去**：
   - `tools.exec.mode: ${CLAW4J_EXEC_MODE:ask}`，注释给 `full`（不判白名单、不批）；
   - `tools.profile: ${CLAW4J_TOOLS_PROFILE:messaging}`，注释给 `coding` / `full`，
     以及「messaging 但要跑一条命令 → `alsoAllow: [Bash]`」这个口子；
   - `quota.tokens-per-user-per-day: ${CLAW4J_QUOTA_TOKENS_PER_USER_PER_DAY:200000}`，
     注释说清 `0` = 显式不限。
2. **`application-local.yml.example` 与本地实配要显式写回原来的值**：本地开发要的是 `full` /
   `full`，不能因为改了全局默认就让人在本机每次跑命令都要点一次确认。这是这两份文件存在的意义
   （「本地什么都开、全局取严」）。
3. `README.md` 里如果有「默认给全部工具」「默认不限额度」的说法，跟着改。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 默认 profile 绑完 `exec.mode` 是 `ask` | `ConfigDefaultsTest#execModeDefaultsToAsk` | 现在绑出来是 `full` | ✅ |
| 默认 profile 绑完工具画像是 `messaging` | `ConfigDefaultsTest#toolsProfileDefaultsToMessaging` | 现在是 `full` | ✅ |
| 默认 profile 绑完额度是 200000 | `ConfigDefaultsTest#quotaDefaultsToPerDayLimit` | 现在是 0 | ✅ |
| local 模板把画像写回 `full`（本地不被这轮改动影响） | `ConfigDefaultsTest#localTemplateShowsEveryTool` | 现在模板里没有这一行，跟着全局默认变成 messaging | ✅ |

复核：2026-12-02 `-Dtest=ConfigDefaultsTest` 11/11 绿（实现前 4/4 红）。

复核：待跑

## 缺口

- **200000 这个数只对「一天几十轮」成立**：多轮长文档、带工具的任务会更快撞线。它是个有依据的
  起点，不是结论；票面不假装它是量出来的。
- **画像默认收到 messaging 之后，升级的部署会突然没有 Bash**：这是 ADR-0066 明确接受的代价，
  没有兼容开关（有开关就等于默认还是 full）。
