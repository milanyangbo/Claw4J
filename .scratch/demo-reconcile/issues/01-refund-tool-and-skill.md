**Status:** resolved

# 演示素材：退款汇总走工具，排查套路走技能

**裁决：** 无需 ADR：这是演示素材——一个只读工具加一份 SOP，不改任何机制；工具的注册与画像登记
沿用 example-sales 现有的做法（`ToolCallbackProvider` + `ToolTierRegistry.external`）。

## Problem Statement

演示原来打算让模型直接用 `Bash` 跑一个 `summarize.py` 得出总数。两处不对：

- **能查业务数据就不该跑脚本**。汇总是对账的事实来源，应该是一个有 schema、有画像、有审计、
  不需要审批的工具；跑脚本的正确用途是"做一次性的、跨源的比对"。
- **技能没进这场戏**。`scripts/` 是技能的标准形态（`SKILL.md` 说怎么做、脚本负责跑），
  演示里一次都没出现。

## Solution

两件东西各给一半信息，模型必须都用：

| 谁 | 给什么 | 为什么非得它 |
| --- | --- | --- |
| 工具 `refundStatusBreakdown` | 库里按 `status` 分组的条数：`refunded 118 / red-flushed 12` | 这是**事实**，只读、不审批、有审计。模型自己数文件数不出来 |
| 技能 `reconcile-triage` | 对账 SOP + `scripts/reconcile.py`：按财务口径出表 | 口径是**做法**，不是数据。脚本跑起来要 exec，于是才有审批 |

差额因此不是 bug，是口径分歧：工具说"库里 118 条 refunded、另有 12 条 red-flushed"，
脚本按旧口径只算前者 → 118；财务把后者也算进去 → 130。第 4 步问人的意义就在这里。

## 做什么

1. `RefundTools`（example-sales）：`@Tool(name = "refundStatusBreakdown")`，读演示 CSV
   按状态分组长；CSV 路径由配置给（默认 `examples/demo/reconcile/refunds-2026-11.csv`）。
   注释写清这是演示适配器，真实部署换成查库。
2. 注册进 `salesToolCallbackProvider`，并在 `salesToolTierRegistry` 里登记——
   这是本仓"新增工具必须同时登记画像"的示范。
3. `examples/skills/reconcile-triage/`：`SKILL.md`（SOP：先拿事实、再按口径出表、
   差异按状态归因、口径拿不准问人）+ `scripts/reconcile.py`（第一版只认 `refunded`）。
4. 文档按新分工重写（台词用真实用户语言、走流式、如实写"等审批会截断本轮"）。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 按状态分组读得出 118 / 12 | `RefundToolsTest#groupsByStatus` | 工具不存在 | ✅ |
| 状态名保持原样，不归一 | `RefundToolsTest#keepsStatusVerbatim` | `red-flushed` 被写成 `RED_FLUSHED` | ✅ |
| 文件不存在时返回一句人话，不抛 | `RefundToolsTest#missingFileIsTextNotException` | 抛异常，模型拿到栈 | ✅ |
| 工具被登记进画像（`external`） | `SalesToolFilterTest#noFilterKeepsTheBusinessTool` | 启动失败并点名 | ✅ |

复核：2026-12-03 `./mvnw -o -pl claw4j-example-sales -am -Dtest=RefundToolsTest test`（3/3 绿）；
脚本两个口径都跑过：`reconcile.py` 默认 → 118 / 206483.00，把 `COUNTED_STATUSES` 加上 `red-flushed`
→ 130 / 231756.00（跑完已还原）。

## 缺口

- **读 CSV 是演示妥协**：真实部署这一步该查库。工具注释里写了，但代码没写抽象——
  等有真库再说，现在加一层接口只是多一个没人换的实现。
- **技能脚本不做跨源比对**：原本想让它比"库 vs 财务 CSV"，现在两边同源，比对是假的。
  脚本只做口径合并，够这场戏用。
