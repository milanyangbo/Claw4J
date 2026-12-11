# 代码审查发现的两处修复

2026-12-11 对 `bd868f40..HEAD` 做 delegation 模式审查，报告见 `2026-12-11-delegate-review.md`。
两处都是可回退的局部修复，无需 ADR。

| 票 | 问题 | 落点 | 状态 |
| --- | --- | --- | --- |
| 01 | 点批准/关卡/超时后，状态条把旧事件时间当停滞，报假的"没有动静" | `index.html` 状态机：本地动作也记一笔推进时间 | resolved |
| 02 | 旧数据里用户原话带"问题："，被外壳回退从中间切掉 | `JdbcSessionQuery.unwrapKnowledgeShell()` 按外壳结构定位 | resolved |
