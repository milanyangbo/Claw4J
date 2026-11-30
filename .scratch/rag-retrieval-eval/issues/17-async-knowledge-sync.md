# 票 17：知识库同步不再阻塞启动（未就绪时等 30 秒再 503）

状态：**已完成（2026-11-30）**。裁决在 **ADR-0046**（不是"无需 ADR"：这条改了启动语义、
请求行为与探针三处，都要留退场条件）。用户裁决两点：未就绪时**等 30 秒、超时 503**；
后台同步失败**保持 fail-fast**（不许"起来了但检索是空的"）。

## 一、为什么

`knowledgeIndexRunner` 是个 `ApplicationRunner`，同步跑完才让启动完成（`RagAutoConfiguration:608`）。
实测两个场景差三个数量级：

| 场景 | 耗时 | 数据来源 |
| --- | --- | --- |
| 热重启（索引未变，111 份全跳过） | **0.10 秒** | `/tmp/run-warm.log`：启动 19:05:57.642 → 同步完成 19:05:57.744 |
| 冷启动（库空 / 切块身份变 / 文档大批改动） | **177.6 秒** | `/tmp/run-local.log`：18:58:36.348 → 19:01:33.963 |

`KnowledgeIndexer` 本身是增量的（内容哈希 + 切块身份，`KnowledgeIndexer:38-48`），
所以日常重启根本不是瓶颈；**要救的是重建库、换 embedding 模型、批量导入、滚动发布**这几种。
滚动发布尤其致命：Pod 起得慢于 `initialDelaySeconds + failureThreshold` 就会被 kubelet 杀掉，
表现成"反复重启、永远起不来"，而日志里只有一句"正在同步知识库"。

## 二、做什么

| # | 改什么 | 要点 |
| --- | --- | --- |
| 1 | 新增 `KnowledgeIndexState`（rag） | `SYNCING / READY / FAILED` + 完成闸门 + 上次统计。**这是唯一的事实来源**，请求侧与健康检查都读它 |
| 2 | `knowledgeIndexRunner` 按 `sync.mode` 分流 | `background`：提交到 `applicationTaskExecutor` 后立即返回；`blocking`：原样同步（保留给测试与"宁可慢也要确定"的部署） |
| 3 | 后台失败仍 fail-fast | 记 ERROR + `FAILED` + `SpringApplication.exit(ctx, () -> 1)`，不许静默降级 |
| 4 | `KnowledgeReadinessFilter`（app） | 只拦 `/api/chat` 与 `/api/chat/stream`；未就绪时**最多等 30 秒**，等到了放行，等不到回 `503 + Retry-After: 5` |
| 5 | `KnowledgeIndexHealthIndicator`（app） | `SYNCING → OUT_OF_SERVICE`、`FAILED → DOWN`、`READY → UP`，进 readiness 组。集群部署靠它挡流量，比应用层判断标准 |
| 6 | 配置 | `claw4j.rag.sync.mode`（默认 `background`）、`on-not-ready`（默认 `wait`）、`wait-timeout`（默认 `30s`） |

为什么健康检查放 app 而不是 rag：`HealthIndicator` 要 actuator，rag 的依赖里没有它，
而 app 本来就带 actuator 且是唯一可部署模块。同理请求过滤器也放 app——`claw4j-channel`
只依赖 core，拉 rag 是反向依赖。

## 三、不做的

- **不放行**未就绪的请求：全量重建时按文件"删旧块 → 插新块"（`KnowledgeIndexer:239-267`），
  期间检索会缺文件，放行会让用户拿到"没有相关资料"——错误答案比错误状态更糟。
- 不做文件系统 watch、不做定时重扫：目录变更仍然只在启动时同步。
- 不做后台重试：失败就是 fail-fast（用户裁决），重试交给编排器重启。
- 不把 `wait-timeout` 做成按请求可调：一个进程一个值，够用。

## TDD 用例清单

| 判什么行为 | 用例名 | 先红的样子 |
| --- | --- | --- |
| 初始 `SYNCING`，标记完成后 `READY` | `KnowledgeSyncStateTest#startsSyncingAndBecomesReady` ✅ | ❌ 现在没有这个类 |
| 一直不就绪时等待超时返回 false（请求侧据此回 503） | `KnowledgeSyncStateTest#awaitTimesOutWhenNeverReady` ✅ | ❌ 无从谈起 |
| 失败被记下且带原因（fail-fast 前要留证据） | `KnowledgeSyncStateTest#failureIsRecordedWithReason` ✅ | ❌ 同上 |
| 未就绪时请求挂住，就绪后正常放行 | `KnowledgeReadinessTest#requestWaitsUntilIndexReady` ✅ | ❌ 现在任何请求都不看索引状态 |
| 等不到就回 503 且带 `Retry-After` | `KnowledgeReadinessTest#notReadyInTimeIs503WithRetryAfter` ✅ | ❌ 同上 |
| 健康检查把 `SYNCING` 映射成 `OUT_OF_SERVICE`（另外两条顺带验了 UP/DOWN） | `KnowledgeReadinessTest#healthMapsSyncingToOutOfService` ✅ | ❌ 没有这个探针 |

**用例是这么落的**：`KnowledgeReadinessTest` 实际 5 条（多出「失败时不谎称正在同步」与「别的路径不被拦」
两条，它们比表里那三条更容易踩错），`KnowledgeSyncStateTest` 3 条。

**实测（人工，2026-11-30）**：

- 异步生效的证据是线程与顺序，不是感觉：`Started Claw4jApplication` 打在 `[main]` 的
  19:22:13.615，`知识库同步完成` 打在 `[task-1]` 的 19:22:13.713——同步不再占着启动线程。
- 探针报了实数：`/actuator/health/readiness` 里 `knowledgeIndex` = `UP`，
  细节 `Stats[indexed=0, skipped=111, removed=0, chunks=440]`、`tookMillis=96`
  （与热重启实测的 0.10 秒一致）。
- 一轮真实问答正常返回并带引用（`见 [1]`），说明未就绪门禁没有误伤正常请求。

**复核**：2026-11-30 `./scripts/verify.sh` 全绿（失败 0 / 错误 0 / 跳过 0），
rag 11 个文件 / 最大 25 条 / 87.7%，app 17 个文件 / 最大 26 条 / 90.0%。

## 五、缺口

- **等待期间会堆连接**：30 秒 × 并发数。HTTP 通道的线程池已是有界池（满了回 503），
  所以堆的上限是池大小，不是无限。
- **流式（SSE）请求**同样被拦：等到了才建 emitter。没做"先建 emitter 再等"，
  那会让客户端看到一个空连接挂 30 秒，比 503 更难排。
- **`background` 下测试的确定性靠配置**：`ApplicationAssemblyTest` 这类走 HTTP 的用例
  会因为过滤器等待而变慢（小语料，实际 1–2 秒），不走 HTTP 的用例（`Bm25SearchTest` /
  `SearchSqlTest`）自己建索引，不受影响。
