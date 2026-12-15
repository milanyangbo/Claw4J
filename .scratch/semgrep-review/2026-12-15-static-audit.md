# 全库静态审查（Semgrep + 项目判据复核）

日期：2026-12-15
提交：4c856144
方式：Semgrep 两轮扫描 + 按项目判据人工复核。只读，未改代码。

## 结论

**没有发现真 bug。** 两轮共 1090 条规则扫过 431 个 main 源文件（55929 行），
只报出 2 条 warning，核对后都是企业微信协议要求导致的误报。
人工复核了配置、提权、并发三类高风险路径，未发现可复现的缺陷。

这不是"系统一定没问题"——静态工具看不到跨调用的语义、状态机时序和本项目特有的判据。
它说明这一轮在能自动化的部分没有漏网之鱼，人工部分也查过最可能藏 bug 的几个点。

## 一、Semgrep 扫描

- 工具：Semgrep 1.189.0，装在隔离 venv（`~/.workbuddy/tools/semgrep-venv`），未污染全局 Python。
- 第一轮：`p/java` + `p/owasp-top-ten`，66 条规则 → 2 findings。
- 第二轮：`p/default` + `p/security-audit` + `p/secrets`，167 条规则 → 2 findings。
- 两轮都是 431 文件、解析率 ~100%、0 错误；结果都是同样那 2 条。
- 结构化结果在 `/tmp/semgrep-claw4j/report.json` 与 `report-wide.json`（临时件，未清理）。

### 2 条 findings 均为误报

| 规则 | 位置 | 判定 |
|---|---|---|
| `cbc-padding-oracle` | `WecomCipher.java:122` 用 `AES/CBC/PKCS5Padding` | 误报。企业微信回调协议规定 AES-256-CBC + PKCS#7，IV 取密钥前 16 字节；换 GCM 平台那边解不开。类注释第 14–23 行写明这是协议定的，不是自研选择。 |
| `use-of-sha1` | `WecomCipher.java:153` 用 `SHA-1` 算签名 | 误报。协议规定 token/timestamp/nonce/encrypt 字典序拼接取 SHA-1，且密钥不参与运算——它只证明发送方知道 token，不提供签名安全性。换 SHA256 签名永远对不上。 |

这两处是"通用安全规则 vs 私有协议"的经典冲突：`Signature` 类是协议的一部分，
规则引擎不理解"协议强制"这一上下文。不建议为消除告警改代码——改了就收不到回调。

## 二、按项目判据的人工复核

静态规则覆盖不到的四类，逐条核对源码后均未发现问题：

1. **凭据启动期探活**（配置七条第 5 条）。AGENTS.md 曾记"RagAutoConfiguration 没调
   `requireResolvable`，文档承诺启动期探但代码没做"。现状已修：`RagAutoConfiguration:248`
   已调用，与 `ModelConfiguration:268`、`QwenModelCondition:81`、`McpEndpoints:104` 同一写法。

2. **配置夹逼/兜底**。扫描出多处 `Math.clamp`/`Math.max` 兜底（`ObservabilityProperties`
   采样率、`ToolSearchProperties` 权重、`QuotaProperties.atHour` 等）。逐处看注释与 ADR：
   都是有意的既定决策，例如 `atHour` 越界归 4 而非按 0 点算，注释写明理由。属存量风格，
   按"不为文风回改"处理，不报 bug。

3. **提权命令解析的 `orElse(null)`**（`ElevatedCommand.java:76`）。担心解析失败被当成
   "无需提权"放行。核对后安全：`level == null` 时 `execute` 第 115–117 行直接返回用法提示
   或当前档，`to == null` 不写审计也不调 `set()`；`allows(principal)` 三重门在第 109 行先拦。
   不存在绕过。

4. **并发位归还**（`TurnSlots` + `ChatClientAgentPort`）。Semaphore 本身原子；三处入口
   `reply`（422–432）、定时（446–454）、`stream`（462–491）都用 `try/finally` 调
   `leaveSlots()`，异常路径不会泄漏 permit。

## 三、这轮没查什么（边界说明）

- 没跑项目自带测试（本轮目标是找 bug 而非验回归；上轮已确认全量 293 用例通过）。
- 没审前端 `index.html` 状态机——上一轮刚审过并修完假停滞，本轮不重复。
- 没读全部 431 个文件。Semgrep 做了全量覆盖；人工只深挖了上述四类高风险路径。
  "没报告问题"不等于"每个文件都逐行看过"。

## 四、建议

- 这两条误报若需要消音，用 Semgrep 的 `nosem` 行内注释标注协议约束，别改算法。
## 五、带业务语义的用例审查（补充，2026-12-15 同日）

静态审完后按建议做了一轮真实行为验证。跑在 Testcontainers 的真实 Postgres 上，`. ./.env` 后执行。

**已有高风险集成测试全部通过**（EXIT=0）：`ApprovalFlowTest`、`ExecApprovalTest`、
`ScheduleFlowTest`、`JdbcTokenBudgetTest`（claw4j-app + claw4j-governance）。
它们覆盖：审批时序（挂起/批准/拒绝/过期/自批/名单外）、冻结件执行、定时任务并发扫描、
额度窗口换点与边界。既有覆盖已经很扎实，不重复造用例。

**补了一个真正的覆盖空白——并发双批同一条审批**（现有测试只验了顺序重批 `ALREADY_DECIDED`，
没验并发争抢）。临时往 `JdbcApprovalsTest` 插入一条方法，8 线程同时 `decide` 同一条请求，
断言只有一个批准落下：

```
==CONCURRENT_RESULT granted=1 alreadyDecided=7 total=8==
```

恰好 1 个 GRANTED、7 个 ALREADY_DECIDED，冻结件只跑一次。机制是 `JdbcApprovals.claim()`
的条件更新 SQL：`where id=? and status='pending' and expires_at > now()`，原子性由数据库保证；
返回值 0 的那方走 `explanationOf(row)` 得到已决冲突。不是靠 JVM 锁，换多实例部署也成立。
临时用例跑完已 `git checkout` 还原，未入库、未改产品代码。

**结论**：这一轮业务语义验证同样没发现 bug。查过的几个"看起来可疑"的点都被现有实现堵住：
- 额度 `allows()`/`charge()` 分离不是超发漏洞——同一用户多轮被 `ConversationLane` 串行锁保护，
  跨用户是不同 principal 各自额度。
- `DecisionRequest` 缺省收窄安全：`always=true` 但 `approved=false` 时 `choice()` 先判 `!approved`
  返回 DENY，不会出现"没批准却长期放行"。
- `ElevatedCommand` 与 `TurnSlots` 的两处（见第二节第 3、4 条）同样干净。

**当时仍未覆盖的两块，已在第六节补验。**

## 六、剩余两块补验（2026-12-15 同日）

上一节留下的两块都实测了，所有临时改动跑完即 `git checkout` 还原，未入库、未改产品代码。

### 6.1 会话隔离——已覆盖，且真库 + 真 HTTP 验过

上一节说"要单独开票写集成用例"是我判断失误：仓库里**已经有**这层测试，而且比我打算写的更强。实跑
`ApplicationAssemblyTest` + `SessionMemoryTest`（`EXIT=0`，27 + 用例全绿）：

- `rejectsAnotherUsersSession`：用户 A 拿用户 B 的 sessionId 请求 `/api/sessions/{id}/messages` →
  404，而不是 200 + 正文。这条正是"列表按人过滤了、逐轮只看 id 就会漏"的那个边界。
- `listsOnlyTheCallersSessions`：列表只回调用者自己的会话。
- `onlyTheOwnerSeesTheTurnsOfASession` / `differentUsersGetDifferentSessions`：框架真语义下读侧归属
  与会话分割。

代码侧确认 owner 来源链：HTTP 端点（列出/逐轮/改名/删除）的 owner 一律来自
`principalResolver.resolve(user).userId()`（请求身份），不从 URL 参数取；读侧 `JdbcSessionQuery`、
写侧 `JdbcSessionAdmin`、召回 `SessionRecallScope` 三处各按 owner 判定。归属键带权限指纹
（`SessionKeys.ownerOf`），换角色/换权限即换归属。结论：**跨 principal 读不到别人的会话**。

一个跑测时的环境坑（已修）：`ApplicationAssemblyTest` 整机装配默认会连 Redis（缓存强依赖，
`127.0.0.1:6379`），本机没起 Redis Stack 时 27 个用例全部 context 启动失败——不是断言红。
当时靠命令行 `-Dclaw4j.advisor.cache.enabled=false` 绕过；根因是这份装配已经显式关了 rag 与沙箱，
却漏了缓存这一项。现已在 `ApplicationAssemblyTest#datasource()` 补上同一口径的显式声明，裸跑
`./mvnw -Dtest=ApplicationAssemblyTest test` 27 条全过，不需要任何 `-D`（票
`.scratch/semgrep-review/issues/01-assembly-test-misses-cache-off.md`）。生产默认仍是开、仍是强依赖，
没有改。

### 6.2 缓存换时间命中——确认命中，且发现默认模型与设计依据不一致

**端到端确认了换时间命中**：往 `SemanticCacheTest` 临时加一条替身向量（分数取真模型实测值
0.9950）和一个用例，先问"上周华东成交额多少"、再问"上上周华东成交额多少"：

```
PROBE_TIME_SHIFT prompts=1 answer=上周华东区成交 128400 元
```

`prompts=1` 表示第二问没调模型——拿到的是上周的答案。这与 `docs/design/semantic-cache.md`
认下的代价一致：框架的键没有"实体/时间"这一维，纯相似度挡不住换时间。属既定取舍，不报 bug。

用真 embedding（`QWEN_API_KEY`，一次性脚本 `/tmp/semgrep-claw4j/verify-embedding.py`）复核了
`docs/design/semantic-cache.md` 的实测表，**发现一处值得记的不一致**：

| 问句 | 文档（v3） | 本次 v3 | 本次 v4（默认） |
| --- | --- | --- | --- |
| 同一句话 | 1.0000 | 1.0000 / 0.9731 | 1.0000 / 0.9349 |
| 换时间（上上周） | 0.9950 / 0.9956 | 0.9950 / 0.9653 | 0.8988 / 0.8488 |
| 换指标（订单量） | 0.9187 / 0.9154 | 0.9187 / 0.8820 | 0.8143 / 0.8035 |
| 换区域（华南） | 0.8968 / 0.9057 | 0.8968 / 0.8780 | 0.7435 / 0.7825 |

（`A / B` 是两组基准：上周华东成交额 / 上周华东区成交额。）

- `CacheProperties.DEFAULT_SIMILARITY_THRESHOLD = 0.93` 的依据（`docs/design/semantic-cache.md`
  那张表）是 **`text-embedding-v3`** 实测的。
- 但 `application.yml` 的默认 embedding 模型是 **`text-embedding-v4`**，且 `.env` 无覆盖——
  **当前默认部署跑的是 v4，阈值却是照 v3 定的**。

后果不是安全方向：v4 相似度整体更低，换时间从 0.9950 掉到 0.8988 反而被 0.93 挡住了，
"给出旧答案"的风险在 v4 下变小。代价在另一侧——v4 下连"词序颠倒"（0.8546/0.8311）和
"同义改写"（0.7523/0.7621）都被挡，语义缓存基本只剩"几乎原样再问一遍"才命中，省不到什么钱。
即**默认配置下这个缓存层接近失效**，而且与文档描述的收益不符。

这不违反"越界不夹逼"那类硬规则（阈值本身合法、无静默降级），属"默认模型换了、阈值的实测依据
没跟着更新"的配置漂移。按项目"改配置不属本轮授权"的边界，本轮**只记录不改**：要修的话是两选一
——把默认模型钉回 `text-embedding-v3`，或按 v4 重量一遍表重定阈值——需要人拍，且后者才符合
"阈值要能指着公开可核的出处"那条。

### 6.3 本轮小结

- 会话隔离：已覆盖、真库真 HTTP 验过，跨用户读不到别人的会话。**无 bug**。
- 缓存换时间：确认命中（既定代价，不报 bug）；顺带发现默认 embedding 模型与阈值实测依据
  不一致，记录待拍。**这轮唯一新增的实质发现，性质是配置漂移，不是运行时 bug**。
- 两处临时用例均已还原；`SemanticCacheTest` 的 PROBE 计数回到 0。
