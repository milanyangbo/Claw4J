# 2026-12-11 代码审查报告（Open Code Review / delegation mode）

## 范围

- 审查方式：`open-code-review-delegate`（宿主模型审查，OCR CLI 只负责选文件与解析规则）。
- 审查目标：`bd868f40..HEAD`，即 `rebuild-spring-ai-2x` 自上次并入 main 后的 13 个提交。
- 选这个范围的原因：当前分支与 `main` 同指向 `cc754758`，工作区改动只有 demo 产物，直接按工作区审会只审到两个临时文件。
- 工具：`ocr` v1.14.11。CLI 警告本机 git 2.37.0 低于其支持下限 2.41.0，但本次 preview / rule 正常返回，未影响结果。

## 覆盖

| 指标 | 数值 |
| --- | --- |
| 变更文件总数 | 16 |
| 可审文件 | 8 |
| 已审文件 | 8 |
| 跳过文件 | 8 |
| 可审覆盖率 | 100% |

跳过的 8 个：3 个 `.scratch/*/issues/*.md`、2 个 README、3 个 `*Test.java`。前 5 个是 OCR `unsupported_ext`，后 3 个是 `default_path`。`SessionMetadataTest` 与 `TurnRecorderTest` 虽不在 OCR 名单内，仍作为旁证读过，用于核对 `visibleUserText` 与 `reasonOf` 的预期行为。

## Rule 分组

- 组 1（`**/*.java`，7 个文件）：拼写、死代码、逻辑错误、NPE、严重性能、线程安全。
- 组 2（`default`，`index.html`）：正确性、安全、性能、可维护性、测试覆盖。

## 发现

### 中：审批/关卡片后立刻显示假的"没有动静"

- 位置：`claw4j-app/src/main/resources/static/demo/index.html`，`renderPhase()` / `stalled()` / `setStatus()`，以及 `approve()`（约 885 行）、`clearWaitingStatus()`（约 322 行）、`questionExpired()` / `approvalsExpired()`（约 632、641 行）。
- 类别：bug；严重度：medium。
- 事实：`lastEventAt` 只在 `handle(event)` 里更新（约 999 行）。而"等你批 / 等你答"转回"继续跑"是本地动作触发的（`approve()` 的 HTTP 回包、`clearWaitingStatus()`、两个超时函数），这些路径都调用 `setStatus('running', ...)`，但都不更新 `lastEventAt`。`stalled()` 只对当前文案是"等你批 / 等你答"免疫；文案一变成"已批准，继续跑"或"继续跑"，免疫就没了，而计时起点还是上次事件（可能几分钟前）。
- 已复现：用同样的函数逻辑喂入 `lastEventAt = now - 180000` 与 `phaseBase = '等你批'`，等待期间显示"等你批"；把 `phaseBase` 改为"已批准，继续跑"后，同一帧立刻显示"已批准，继续跑 · 已经 3 分 0 秒没有动静"。
- 影响：这一轮改动的目的就是"把在算和卡住分开"，但用户在审批卡上停留超过 60 秒再点批准，点下去的那一刻反而会被告诉"3 分钟没有动静"——恰好在他让流程继续的时刻报卡住。同类路径还有关掉提问卡、审批超时。
- 建议：所有本地状态切换在调用 `setStatus('running', ...)` 的同时刷新 `state.lastEventAt`（等价于"刚有过动作"），或者给 `stalled()` 一个显式的"这一轮刚被用户推动"的时间窗字段，别用事件时间代替动作时间。

### 低：旧数据的外壳回退会误切含"问题："的用户原话

- 位置：`claw4j-agent/src/main/java/io/github/claw4j/agent/session/JdbcSessionQuery.java`，`unwrapKnowledgeShell()`（约 181 行）。
- 类别：bug；严重度：low。
- 事实：回退用 `lastIndexOf("\n\n问题：")` 找分隔符。若旧数据里用户原话自身含这个串，取到的是用户话里的那个，不是外壳的那个。
- 已复现：外壳 + 原话 `"先看这张表\n\n问题：再看那张表"`，切出结果是 `"再看那张表"`，前一半用户原话丢了。
- 影响：只影响票之前落库、且 metadata 里没有 `USER_TEXT` 的行；新数据优先取 metadata，不走这条路。测试 `plainTextIsLeftAlone` 只覆盖了"整段是用户原话"，没覆盖"用户原话里带分隔符"。
- 建议：分隔符改为从开头按结构定位（头 → 资料 → 用法 → 问题），或要求 `\n\n回答：` 之前的最后一段与某个已知模板形状匹配；至少加一条含分隔符的用例。因为只影响存量数据，不是本轮必修。

## 重大行为变化（非缺陷，需知悉）

- 用户消息现在带 `metadata[claw4j.userText] = 脱敏后的原话`。核对过 Spring AI 2.1 源码：`UserMessage.mutate()` 保留 metadata，`Prompt.augmentUserMessage(String)` 走 `mutate()`，`SessionEventCodec` 把 `message.getMetadata()` 写进库、读回时还原。所以知识库改写后落库的仍是完整外壳（框架前缀匹配不受影响），而展示层能拿到原话。
- `chatClient.prompt(String+String)` 改成 `prompt().user(u -> u.text(...).metadata(...))`；`Prompt(String)` 的源码就是 `new UserMessage(content)`，两条路等价，只是后者多带一份 metadata。
- `AuditEvent` record 增加末位分量 `reasonCode`，7 个内部构造点与 1 个测试构造点都已补齐；`reason_code` 列的 check 约束已含 `no_visible_payload`，`ck_audit_event_outbound_reason` 只管 `kind='message'`，run 行写这个值不会被挡。
- 页面结束文案从"空闲"改为"答完了，等你"或"这一轮没有产出"；这是有意的语义变化，不算缺陷。

## 排除的疑点（核对后不成立）

- **跨权限串答案**：`scopeOf` 是 `userId | sha256(系统提示词)`，含权限指纹与日期，guest 命中 admin 不成立。
- **缓存命中不落库**：`AdvisorOrder` 已写明是认下的代价；记忆 `+1000` 必须在循环内，缓存 `+250` 必须在循环外，顺序改不了。
- **非流式分支永远记不上 reasonCode**：`response = ...chatResponse()` 在此分支不会为 null（为 null 时前面 `cappedText` 已经 NPE），所以 `response != null` 恒真。但票 03 讲的是流式空转（`lastResponse == null`），非流式走到这里一定有响应；真无响应的异常路径由 `catch` 记 `failed`。这不是漏记。
- **metadata 落不了库**：见上，codec 往返保留。

## 未做

- 未改任何代码，未提交。工作区原有的 `examples/` 下 5 个未跟踪/已改文件保持原样。
