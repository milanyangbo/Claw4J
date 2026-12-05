# 票 11：白名单扫描要认出引号——引号里的分隔符不算多段命令

**Status:** resolved

**裁决来源：** 修订 ADR-0030「配置白名单按整条匹配 + 拒绝控制符」那一行；
照 OpenClaw 的 `exec-authorization` 口径（解析后再判，解析不确定就退回审批）。

## 一句话

`grep -n "R-1\|R-2" f.csv` 是一条命令，但现在的白名单把它当成"两条命令"拦下来等审批。
判据是字面扫描，不看引号。

## 事实

- `ExecPolicy#hasControlOperator`（`claw4j-core/.../exec/ExecPolicy.java:177`）对整条命令
  逐字符找 `; | & > < ` 与换行、`$(`，找到就否决。注释里写明了代价：
  「引号里的分号（`echo "a;b"`）同样会被拒：这一层不解析引号，宁可少放一条」。
- `ExecPolicy#segments`（`:496`）同样"不解析引号"，`echo "a;b"` 会被拆成两段。
- ADR-0030 第 316 行已记下差异：配置白名单整条匹配、放行表按命令段匹配，**两者都走 `permits`**；
  所以引号这一条对两个入口都一样误伤。
- OpenClaw 的做法（官方 exec-approvals 文档）：先把命令行解析成 argv，按顶层段切开，
  `&&`/`||`/`;` 要求**每一段**都命中 allowlist；参数再用 `argPattern` 约束；
  解析不确定的形态（`$()`、反引号、转义引号后的 glob、动态谓词）fail-closed 退回审批；
  **重定向仍不支持**；解释器内联（`python -c`、`node -e`、`awk`、`sed`、`find -exec`）由
  `strictInlineEval` 一律走审批。
- 实测代价：2026-12-04 演示实跑里，`grep -n "R-…\|R-…"` 与 `pwd && ls` 各换来一次审批，
  而一次审批会把当前这一轮结束掉（ADR-0053 裁决 1），长任务因此被打散成多轮。

## 方案

给 `hasControlOperator` 换成**引号感知扫描**（单引号、双引号、反斜杠转义），只改这一处判据：

| 形态 | 现在 | 改后 |
| --- | --- | --- |
| `grep 'a\|b' f` | 否决（含 `\|`） | 放行（引号内） |
| `echo "a;b"` | 否决 | 放行（引号内） |
| `ls && cat x` | 否决 | **仍否决**（引号外） |
| `ls > out` | 否决 | **仍否决**（引号外） |
| `sh -c "a; b"` | 否决 | **放行**（`sh` 在名单里时）：与 `sh -c "a b"` 是同一件事，见下方修订 |
| `bash -c 'x'`（不带分隔符） | 否决 | 仍走 `strictInlineEval` 的既有判定，不在本票放宽 |

~~最后一行是本票的安全底线：**引号内出现分隔符时，只有"这一段的可执行名不是内联求值解释器"才跳过**。
不依赖 `strictInlineEval` 开关（它默认可能是关的），否则等于给 `sh -c "任意命令"` 开一条路。~~

**修订（2026-12-04，用户裁决）**：上面划掉的那条不是安全底线，因为它挡不住同一风险的近邻形态——
`sh -c "rm -rf y"` 不带分隔符，按 `sh` 直接放行；加一个 `;` 就要问人。挡的是形状，不是风险。
上游的分工也是两条：允许列表只认 argv 的可执行名，内联求值是另一档策略（`strictInlineEval`）。
所以本票改为**白名单不再判解释器**，`sh -c "a; b"` 与其他 `sh -c` 命令一样按名单放行；
要一律问人就打开 `strictInlineEval`（`forceAsk` 那里仍然按 `INLINE_EVAL_FLAGS` 拦，与本票无关）。
起因：演示里 `cat … | awk -F',' 'NR>1 && $4=="refunded" {…}'` 的 `awk` 已在名单里，
却因为引号内那个 `&&` 换来一次审批，而一次审批会结束当前这一轮。

`segments` 必须一起改。先前以为它只服务"落放行表"，实测发现 `analysisOk`（`:359`）也走它：
`grep 'a\|b' f` 现在会被拆成 `grep 'a` 与 `b' f`，第二段出不了 pattern，于是 `analysisOk=false`，
`requiresApproval` 直接为真——**只改 `hasControlOperator` 拦不住这次审批**。
引号感知之后拆段同时变准，落放行表时也只会落一条 `grep`，不会落半截 `b'`。

**不做**：不改 `argumentProblem` / `inlineEval` 的既有判据；不做完整的 shell 词法分析
（不处理 `$(...)` 内部、不处理 here-string）；不解析 glob。

## TDD 用例清单

| 判什么行为 | 用例名 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 引号里的竖线/分号/转义引号不算控制符 | `ExecPolicyTest#quotedSeparatorsAreNotControlOperators` ✅ | 现状 `permits` 见 `\|` 就否决，断言 true 红 |
| 引号外的分隔符与重定向仍然一票否决 | `ExecPolicyTest#separatorsOutsideQuotesAreStillRefused` ✅ | 改成"整条命令都跳过引号"时红 |
| 解释器内联求值不归白名单管，问不问看开关 | `ExecPolicyTest#inlineEvaluationIsNotTheAllowlistsBusiness` ✅ | 原用例 `interpretersHidingSeparatorsInsideQuotesStillNeedApproval` 断言 `permits` 为假，修订后按新口径断言为真，并补 `forceAsk`（`strictInlineEval=true`）仍为真 |
| 引号里的竖线不被拆成两段 | `ExecPolicyTest#quotedPipeStaysInOneSegment` ✅ | 现状 `segments` 回两段，断言一段红 |
| 走完整判定：这条命令直接跑，不弹审批 | `ExecPolicyTest#quotedPipeRunsWithoutAsking` ✅ | 现状 `verdict` 回 `ASK`（`analysisOk=false`），断言 `RUN` 红 |
| 引号外带分隔符的整命令仍然被拒（回归） | `ExecToolTest#allowlistRefusesShellControlOperators` ✅ | 改动越过引号边界时红 |

用例合并过：原计划 7 条，落成 5 条——`claw4j-core` 的测试文件已到 30 个上限，单文件 `@Test` 上限 26，
只能按"同族行为"合成一条（单引号/双引号/转义引号是一族，三种解释器是一族）。

复核：2026-12-04 `./mvnw -o -pl claw4j-core -am -Dtest=ExecPolicyTest test` —— 25 用例全过；
先红时是 4 条失败（引号 3 条 + 分段 1 条），把 `hasControlOperator` 与 `segments` 改成引号感知后转绿。
门禁 `./scripts/verify.sh` 另抓到两处结构问题并已修：`BuildContractTest#noHandWrittenShellInvocations`
（javadoc 里写了字面 `sh -c`）与 core 单文件 27 条 `@Test` 超上限（拆成 5 条同族用例）。

## 缺口

- 只处理引号；`$()`、反引号维持"一律否决"（比 OpenClaw 更严，方向一致）。
- 不解析 AST/glob：`'` 与 `"` 的语义差异（单引号内不转义）本票照 shell 处理，但不追求完备。
- 与放行表（`exec_allowlist`）共用 `permits`，所以两个入口同时改善；ADR-0030 第 316 行要同步改一行。
- **修订后留下的口子**：默认 `strictInlineEval=false` 时，名单里的解释器（含 `awk`/`python3`）加内联代码
  不经审批就能跑。这与"名单里写谁"是同一个决定，部署若不接受就打开 `strictInlineEval`；
  另外 `awk 'script' file` 的位置参数形态**不在** `INLINE_EVAL_FLAGS` 的判定里（只看 `-e`/`--source`），
  打开开关也拦不住——这是既有缺口，本票没改。
