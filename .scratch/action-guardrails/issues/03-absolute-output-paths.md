# 票 03：产物路径写成容器内绝对路径，写文件用 Write 而不是 shell 重定向

**Status:** resolved

**裁决来源：** 无需 ADR：只改技能正文（一份 SKILL.md），不动代码、不动契约。

## Problem Statement

`recon32` 里客户说明写到了 `examples/reconcile-2026-11-client-note.md`——工作区根目录，
而它该在 `examples/demo/reconcile/client-note-2026-11.md`。两个坑叠在一起：

1. **路径是模型现拼的**。技能里给的是相对写法（`demo/reconcile/client-note-<月份>.md`），
   执行环境是容器、工作区挂在 `/workspace`，模型把前缀和后缀拼错是必然，不是偶发。
   凡是"产物落到某个约定位置"的技能都有这个问题。
2. **写文件走了 shell 重定向**（`cat > … << EOF`）。后果有三：这一动作要多走一次审批；
   审计里只剩一条 `Bash`，事后看不出写了哪个文件；文件工具的边界检查也没经过。

## 做什么

在 `examples/skills/reconcile-triage/SKILL.md` 里加一节「产物写在哪、用什么写」：

- **路径一律写容器内绝对路径**，并且给完整文件名（含月份占位）；相对写法不再出现。
- **写文件用 `Write` / `Edit`**，不要用 `cat >`、`tee`、`dd` 之类：前者不触发审批、审计里有名有姓，
  后者会把"写文件"藏进一条命令里。
- 这条规则对**所有**技能成立，所以判据是可以在任意技能上复跑的 grep，而不是"这一场有没有写对"。

## TDD 用例清单

| 判什么行为 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 技能里的产物路径都是容器内绝对路径 | `grep -n "client-note" examples/skills/reconcile-triage/SKILL.md` 只出现 `/workspace/...` | 出现相对写法 | ✅ |
| 技能里点明写文件用 Write/Edit | `grep -n "不要用 \`cat >\`" examples/skills/reconcile-triage/SKILL.md` | 命中 0 | ✅ |
| 这条规则能复用到别的技能 | 对 `examples/skills/*/SKILL.md` 跑同一条 grep，命中的都是绝对路径 | 别的技能仍是相对写法 | ⏳ |

复核：2026-12-05 手跑两条 grep：

- `grep -n "client-note" examples/skills/reconcile-triage/SKILL.md` → 只有第 127 行的
  `/workspace/demo/reconcile/client-note-<对账月份>.md`（第 34 行那张表是"宿主 ↔ 容器"的映射说明，
  故意保留两侧写法）；
- `grep -n "不要用 \`cat >\`" …` → 命中第 129 行。

同时把技能里其余相对写法（明细、对账单、异议清单、台账）一并改成 `/workspace/...`；
目录摘要随之变化，已同步 `examples/skills/.review/reconcile-triage.properties`。

## 缺口

- **只改了这一个技能**。要成为"所有技能都守"的规则，得有一条闸去扫 `examples/skills/*/SKILL.md`
  里的路径写法——那要先定"什么算产物路径"（模板变量、可选文件都算不算），本轮不做，记在这里。
- **shell 重定向写文件没有框架层的拦法**：`>` 已经是控制符（走审批），但没被当成"写文件"来
  走文件工具的边界检查。真要做，得在 `ExecPolicy` 里识别写重定向并转成文件写入路径，
  那会连带打死 `cmd > /dev/null` 这类正常用法，成本明显高于收益，本轮明确不做。
