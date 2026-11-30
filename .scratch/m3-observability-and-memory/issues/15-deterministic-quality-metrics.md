# 15: 确定性质量信号做成指标（检索命中、空答）

**Status:** resolved

**What to build:** 把已经在 span 上、但只能逐条点开看的确定性信号做成 Micrometer 指标，
让「这一小时检索命中率掉了没有」「空答变多了没有」能一眼看出来。**不引入任何模型调用**。

## 一、为什么是这一批

质量信号分三档（实时确定性 / 准实时 judge 采样 / 离线回归）。这一票只做**第一档**：

- 判定不需要模型，成本为零，可以全量；
- 判据是客观的（命中没命中、空没空），不依赖判定者；
- 现在这些数字已经在 span 属性里（`claw4j.rag.*`、`outcome`），只是没进指标出口，
  所以「趋势」和「告警」都做不了。

judge 采样是票 16，不在这里。

## 二、范围（三项）

| 信号 | 现在在哪 | 这一票做什么 |
| --- | --- | --- |
| 检索命中率 | `claw4j.rag.retrieve` 的 span 属性 `top_score` / `candidates` / `injected` | 记成指标：`top_score` 分布 + `injected` 分布 + 空召回计数 |
| 空答率 | 没有 | 回答内容为空（trim 后长度 0）时记一次 |
| 工具失败率 | **已有**：`claw4j.model.tool.calls{outcome=ok\|error}` | 不重复做，只在验收文档里补判据 |

指标名沿用现有的 `claw4j.*` 前缀。**OTel 标准里没有质量指标**（标准只有 token/时长/评估**事件**），
所以这一层是自己定的名字，不冒充标准——票 13 已经把标准名与自造名分开写过。

## 三、方案

1. `KnowledgeRetrievalPipeline` 加 `MeterRegistry`（`micrometer-core` 已在传递依赖里，不引新依赖）：
   - `claw4j.rag.top_score`：DistributionSummary（无检索结果时不记）
   - `claw4j.rag.injected`：DistributionSummary（每轮注入几段）
   - `claw4j.rag.empty_recall`：Counter，`candidates == 0` 时 +1（这是最该告警的一条）
2. `ChatClientAgentPort`：答案 trim 后为空时 `claw4j.answer.empty` +1，带 `channel` 标签。
3. 装配：`ObjectProvider<MeterRegistry>`，没有就只上 span（与现有写法一致）。

## 四、裁决

**no ADR needed**：只加指标与一个可选依赖注入，不改行为、不改契约、不加依赖；删掉即回退。

## 五、TDD 用例清单

| 判什么行为 | 用例名 | 先红的样子 |
| --- | --- | --- |
| 一次检索记下 top_score 与注入段数 | `KnowledgeRetrievalTest#topScoreAndInjectedAreRecorded` ✅ | ❌ 现在只有 span 属性，指标名一个都查不到 |
| 一段都没召回时记一次空召回 | `KnowledgeRetrievalTest#emptyRecallIsCounted` ✅ | ❌ 无从谈起 |
| 模型回了空串时记一次空答 | `ChatPipelineTest#emptyAnswerIsCounted` ✅ | ❌ 现在空答与正常答没有区别 |

**落在哪**：rag 那两条没有新建测试文件——`claw4j-agent` 已有 18 个测试文件，超过
`scripts/verify.sh` 的 14 个上限（既存问题，另行处理），再开一个只会更红。
放进 `KnowledgeRetrievalTest`（21 → 25 条，仍在 26 以内）。

复核：2026-11-30 `./mvnw -o clean verify`（带 `.env`）11 模块全绿。

## 六、缺口（不勾进验收）

- **没有告警规则**：这一票只让数字可见。阈值与通知要另配（Prometheus 或 Langfuse Alerts），
  在「有没有人值守」定下来之前不做。
- **结构化输出校验失败**：当前没有强制结构化输出的链路，没有对象可测，不硬凑。
