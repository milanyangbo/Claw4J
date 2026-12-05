**Status:** resolved

# 素材：把「登记台账」做成必然要批的一步

**裁决：** 无需 ADR：台账是演示数据，登记脚本是技能里的脚本，口径与 `reconcile.py` 一致。

## Problem Statement

第 7 步要演的是"这一步要动共享的东西，所以停下来等批"。现在这条不成立：

- 模型完全可以 `Write` 直接覆盖台账——内建写文件不走 `exec`，不触发任何审批；
- 就算走 `exec`，`python3` 在白名单里，也不会被拦。

审批只在"`exec` 命令不在白名单"时发生（`ExecPolicy#permits`：整条命令等于某项或以「某项 + 空格」开头，
且不含控制符）。所以要把这一步做成必然，登记动作得是**白名单之外的命令**。

## Solution

1. `examples/demo/reconcile/ledger.csv`（新）：财务共享台账，预置两行历史（9 月、10 月）。
   表头 `登记日期,对账月份,差异条数,差异金额,说明`。
2. `examples/skills/reconcile-triage/scripts/register.sh`（新）：**bash 脚本**，按参数往台账追加一行，
   只追加不改历史。用 `bash` 是因为它不在 `exec.allow=python3` 里 —— 这是设计，不是巧合。
3. `SKILL.md` 加一节「登记台账」：结果要进台账，用这支脚本；写明"台账是共享的，改动要人批"，
   让它先申请、别改用别的方式绕。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 脚本能追加一行，历史行不动 | 手跑 `bash register.sh --ledger /tmp/l.csv …` | 覆盖了整个文件 | ✅ |
| 缺参数时不写文件、退非零 | 手跑不带 `--ledger` | 静默写了半行 | ✅ |
| 技能摘要随新脚本更新 | 跑仓库的摘要算法对目录求和 | `AgentSkills` 报「内容已变更，未加载」 | ✅ |

复核：2026-12-04 手跑。`register.sh` 追加后 `/tmp/ledger-test.csv` 由 3 行变 4 行、前三行逐字未变；
不带 `--ledger` 时打印「缺参数：--ledger」、退出码 2、文件未动。
目录摘要 `365d0b1d…acab1f39` 写进 `.review/reconcile-triage.properties`，
`./mvnw -o -pl claw4j-core -Dtest='SkillTrustTest,SkillCatalogTest' test` 绿。

## 缺口

- 台账是 CSV 不是数据库。真实部署这一步该写财务系统，演示里退化为追加一行。
- 审批"必然发生"依赖 `exec.allow=python3` 这个部署选择。若把 `bash` 也加进白名单，第 7 步就不再有审批——
  文档里要写清这个前提。
