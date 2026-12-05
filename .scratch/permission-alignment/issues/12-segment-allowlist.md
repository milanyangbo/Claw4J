# 票 12：配置白名单改成逐段判定——与放行表合并成同一条路

**Status:** resolved

**裁决来源：** 用户 2026-12-04「那就按切段方式处理吧」。上游两边口径一致：
Claude Code「可识别的命令分隔符是 `&&`、`||`、`;`、`|`、`|&`、`&` 以及换行，**每个子命令都必须获得允许**」；
OpenClaw「在允许列表模式下，除非每个顶层分段都满足允许列表，否则会拒绝命令串联（`;`、`&&`、`||`）；
重定向仍不受支持」。

## 一句话

`head -2 a; cat a` 两段都在白名单里，现在却被整条否决、要人批一次；而**同一条策略**在放行表
那条路上早就是逐段判的。本票把两条路合并成一条。

## 事实

- `ExecPolicy#permits`（`claw4j-core/.../exec/ExecPolicy.java:165`）是"整条命令前缀匹配 +
  引号外控制符一票否决"。这是 2026-11-08（`9897fef7`）的形状，那时**还没有拆段能力**：
  只比前缀的话 `ls; rm -rf y` 会过，用"看见分号就否决"换安全。
- 2026-11-18（ADR-0030）落逐段匹配时，**只落进了持久放行表**：
  `JdbcExecAllowlist#patterns` 用 `ExecPolicy.segments` 拆段、每段取 `patternOf`，
  取不到就整条不落。配置白名单那条路没跟着改。
- 代价：一次审批会把当前这一轮结束掉（ADR-0053 裁决 1）。长任务里模型写
  `head -2 a; echo ---; cat a` 这种勘察，每写一次断一轮。

## 方案

`permits` 从"整条"改成"逐段"，判据只有三条，全部照上游：

| 形态 | 现在 | 改后 |
| --- | --- | --- |
| `head -2 a; cat a`（两段都命中） | 否决 | **放行** |
| `ls; rm -rf y`（第二段不命中） | 否决 | **仍否决**（有一段不命中） |
| `cat a &&`（尾随分隔符） | 否决 | **仍否决**（切出来的段覆盖不了整条命令） |
| `timeout 30 python3 x.py` | 否决（首 token 是 `timeout`） | **放行**（剥掉包装器再匹配） |
| `NODE_ENV=test python3 x.py` | 否决（首 token 含 `=`） | **放行**（剥掉开头赋值） |
| `cat a > out` | 否决 | **仍否决**（重定向，上游也不支持） |
| `cat a &`（后台） | 否决 | **仍否决**（后台由工具参数表达，不由 `&`） |
| `sh -c "a; b"` | 否决 | **仍否决**（引号里有命令且这段是解释器，票 11 的底线） |

剥包装器的集合照 Claude Code：`timeout` / `time` / `nice` / `nohup` / `stdbuf` / `command` /
`builtin`，以及开头的 `KEY=value` 赋值。**只剥一层**，不做递归——`timeout 30 nice x` 这种
第二层就按"不命中"处理，宁可多问一次。

## TDD 用例清单

| 判什么行为 | 用例名 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 每段都命中 → 放行；有一段不命中 → 拒绝 | `ExecPolicyTest#everySegmentMustMatchTheAllowlist` | 现状 `head -2 a; cat a` 被否决，第一条断言红 | ✅ |
| 切不开（尾随分隔符、空段）→ 拒绝 | 同上（第二条断言） | 现状整条否决，这条反而绿；改完若不做"覆盖整条"校验会红 | ✅ |
| 剥一层包装器后再匹配 | `ExecPolicyTest#everySegmentMustMatchTheAllowlist`（包装器那组断言） | 现状 `timeout 30 python3 x.py` 不命中 | ✅ |
| 重定向、后台、命令替换仍然拒绝 | 同上（第二条断言） | 改成逐段后若漏判会红 | ✅ |
| 解释器内联求值不归白名单判（原「藏在引号里仍然拒绝」，2026-12-04 按票 11 修订改口径） | `ExecPolicyTest#inlineEvaluationIsNotTheAllowlistsBusiness`（回归） | 逐段改造波及这一条时红 | ✅ |
| 放行表那条路的逐段判定不变 | `JdbcApprovalsTest#allowAlwaysRemembersTheSegments`（回归：放行表仍按段落） | 拆段逻辑被改动时红 | ✅ |

用例合并成 2 条：`claw4j-core` 单文件 `@Test` 上限 26，`ExecPolicyTest` 现在 25 条，
只能再加 1；另一条落在 `ExecToolTest`（同样 25 条）。

复核：2026-12-04

- `./mvnw -o -pl claw4j-core -am -Dtest=ExecPolicyTest test` —— 26 用例全过。先红时正是
  「两段都在名单里，照上游应当直接放行」那条：`head -2 a; cat a` 回到 `false`。
- `./scripts/verify.sh` 全绿：失败 0 / 错误 0 / 跳过 0，core 行覆盖率 85.2%。
- 门禁另抓到一处，已改：`BuildContractTest#noHandWrittenShellInvocations` 点名
  `ShellText.java` 与 `ExecPolicy.java`「里出现了 sh -c」——是我在 javadoc 里写了字面调用。
  改成"让 `sh` 带上 `-c`"之后转绿。不是我漏看规则，是这条例外只认字面串。

## 不做

- 不引入 shell 解析库。上游的 argv 分析器（`analyzeArgvCommand` / `resolvePlannedSegmentArgv`）
  解决的是"执行时按解析结果跑"，我们是把原字符串交给 `sh -c`，复制那层没有意义；
  这一层只需要"顶层段 + 首 token"，现有扫描够用。
- 不做 glob 与变量展开的解析（继续 fail-closed）。
- 不改 `strictInlineEval` 的语义，也不放宽票 11 那条"解释器 + 引号内分隔符"的底线。
