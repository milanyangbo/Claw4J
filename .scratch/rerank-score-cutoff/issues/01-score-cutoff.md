# 01: 重排分写回并按分剔除

**What to build:** 重排成功后把 `relevance_score` 写回 `Document.score`，并按
`claw4j.rag.rerank.min-score` 剔掉低于阈值的段落；重排服务失败时默认让这一轮失败
（`on-failure=fallback` 才退回原顺序，且不写回、不剔）。

**裁决：** [ADR-0060](../../../docs/adr/0060-rerank-score-cutoff.md)

**Blocked by:** —

**Status:** resolved

## 做什么

- `RerankDocumentPostProcessor` 配置收成 `Settings(url, model, timeout, candidates, minScore, failFast)`；
  `process()` 在重排成功后：
  - 按返回下标重排，并把 `relevance_score` 写回 `Document.score`（`mutate().score(...)`）；
  - `minScore > 0` 时剔掉"有重排分且低于阈值"的段落；
  - 服务没点到的候选保留（分仍是融合分，不能拿来判）；
  - 剔空返回空列表——下游落 `KnowledgeHitKind.NONE`。
- 失败分两种，不再混为一谈：
  - **服务失败**（非 200、超时、连接失败、响应缺 `results`）→ `on-failure=fail`（默认）抛
    `IllegalStateException`，这一轮检索失败；`fallback` 退回原顺序、不写回、不剔。
  - **没有凭据** → 装配期就失败（`SecretValue#requireResolvable`），服务起不来。运行期取不到
    （启动有、后来没了）按 `on-failure` 当故障处理，不静默跳过。
- `RagProperties.Rerank` 新增 `minScore`（默认 `0.5`，越界绑定期抛）与 `onFailure`
  （`fail` / `fallback`，拼错绑定期抛）。
- 链路侧：`empty_recall` 改判**剔之前**的召回条数，span 新增 `claw4j.rag.recalled`；
  `top_score` 的描述改成"重排开着时是重排分"。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 低于阈值的段落被剔掉，顺序不变 | `RerankScoreCutTest#dropsDocumentsBelowTheThreshold` | 现在的 `process()` 恒定返回原条数，阈值传进去也没人读 | ✅ |
| 分数写回的是重排分，不是融合分 | `RerankScoreCutTest#writesRerankScoreBack` | `relevanceScore` 从未被写入，`getScore()` 仍是 0.9 那个融合分 | ✅ |
| 重排服务失败就让这一轮失败 | `RerankScoreCutTest#failedRerankFailsTheTurn` | 上一版恒退回原顺序：端点挂了照常回答，检索质量悄悄换了一档 | ✅ |
| 配了 fallback 才允许静默降级，且不写回不剔 | `RerankScoreCutTest#fallbackKeepsEverything` | 退回原顺序却照剔，就是拿融合分撞重排阈值 | ✅ |
| 运行期取不到凭据：当失败，不静默跳过 | `RerankScoreCutTest#missingCredentialAtRuntimeFails` | 上一版 DEBUG 跳过：每轮检索少几段，而症状与"文档里没写"分不开 | ✅ |
| 开着重排却没凭据：启动失败 | `RerankScoreCutTest#rerankEnabledWithoutCredentialFailsAtStartup` | `requireResolvable` 写了 javadoc 却没被调用，缺 key 的部署照样起得来 | ✅ |
| 默认阈值不是 0（默认要真剔） | `RerankScoreCutTest#defaultThresholdActuallyCuts` | 默认 0 等于功能默认不生效，政策题照样注入沾边段落 | ✅ |
| 服务没点到的候选保留（分不可比） | `RerankScoreCutTest#unscoredCandidatesSurvive` | 拿融合分去比阈值，那一条被误剔 | ✅ |
| 阈值 0 一段都不剔 | `RerankScoreCutTest#zeroThresholdKeepsEverything` | 把 0 当成"剔掉 0 分以上"或漏判，默认值就成了开关 | ✅ |
| 全低于阈值时返回空（零命中可达） | `RerankScoreCutTest#cuttingEverythingYieldsEmpty` | 剔空后回退原列表，"零命中"这一档永远不出现 | ✅ |
| 阈值越界启动失败 | `RerankScoreCutTest#invalidThresholdFailsAtStartup` | 静默夹成 1.0，表现为"知识库永远零命中" | ✅ |
| 失败策略拼错启动失败 | `RerankScoreCutTest#invalidFailureModeFailsAtStartup` | 静默回落成 fail，配了 fallback 却整轮失败 | ✅ |
| 剔空之后这一轮判 NONE，且不算空召回 | `RerankScoreCutTest#emptyAfterCutLandsInNone` | 池子被剔空后计成 `empty_recall`，把"阈值配高了"混进"该告警的那条" | ✅ |
| 默认模式与 fallback 模式的失败行为 | `KnowledgeRetrievalTest#rerankFailuresReturnCandidatesAsIs` | 这条原来验的是"失败一律原样返回"，现在验的是 fallback 那一路 | ✅ |

## 反例（证明测试不是空跑）

- `cut()` 直接返回 `ranked.documents()` → `dropsDocumentsBelowTheThreshold`、
  `cuttingEverythingYieldsEmpty`、`emptyAfterCutLandsInNone` 三条同时红。
- `failed()` 的 `settings.failFast()` 短路成恒 false → `failedRerankFailsTheTurn` 红。
- 去掉装配期的 `apiKey.requireResolvable(secrets)` → `rerankEnabledWithoutCredentialFailsAtStartup` 红。

## 缺口与已知边界

- **上限是阈值本身**：`relevance_score` 跨请求不可比，一个数不可能同时适配"售后合同"与
  "英文手册"。默认不剔，配了才生效。
- **重排关掉时它不生效**：没有重排分可判。配置挂在 `rerank` 段下，这是结构上的声明。
- **与 OpenClaw 的默认值不同**：它的 `memory.search.query.minScore` 默认 `0.35`
  （clamp 到 `[0,1]`），判的是**融合分**；我们判的是**重排分**，所以取行业默认值 `0.5`
  （Cohere Rerank 5 公布的跨域区间 0.47–0.53 的中点），而不是它的 `0.35`。要不要给融合分也补一条下限，是另一张票
  （位置在融合之后、重排之前）。
- **剔空与没召回的区分**：`claw4j.rag.injected` 掉到 0 + `empty_recall` 不涨。

## 复核

复核：2026-12-02 `./scripts/verify.sh` —— 13 个模块 BUILD SUCCESS，失败 0 / 错误 0 / 跳过 0，
全仓 1221 条用例；`claw4j-rag` 14 个测试文件、行覆盖率 90.7%。
