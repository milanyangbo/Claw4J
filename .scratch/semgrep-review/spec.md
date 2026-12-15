# 全库静态审查：票表

| 票 | 主题 | 状态 |
| --- | --- | --- |
| 01 | 装配测试漏关语义缓存，本机没 Redis Stack 就整类红 | resolved |
| 02 | 画像矩阵依赖本机 Postgres 与 Redis，全量 verify 6 条红 | resolved |

审查报告见 `2026-12-15-static-audit.md`。此前两张票（`01-false-stall-after-local-action`、
`02-shell-cut-splits-user-text`）收在 `.scratch/ocr-review/`，不在这里重复列。
