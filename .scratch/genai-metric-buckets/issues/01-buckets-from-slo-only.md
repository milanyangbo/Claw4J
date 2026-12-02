# 01: 指标桶只按 SLO 边界发

**What to build:** 一条时长指标不再发布 285 个桶、两条 token 分布不再各发 276 个。桶只剩代码里
那套 SLO 边界（时长 12 + `+Inf`、token 14 + `+Inf`），`histogram_quantile` 才算得出来；
`percentiles` 那两条只让人以为有 p95 可查，一并删。

**裁决：** [ADR-0065](../../../docs/adr/0065-genai-metric-buckets-and-missing-tokens.md)

**Blocked by:** —

**Status:** resolved

## 做什么

1. **`claw4j-app/src/main/resources/application.yml` 删掉两段**：
   - `management.metrics.distribution.percentiles-histogram` 下四行
     （`inference.duration`、`time_to_first_chunk`、`operation.input_tokens`、`operation.output_tokens`）；
   - `management.metrics.distribution.percentiles` 下两行（`inference.duration`、`time_to_first_chunk`）。
   原地写一句注释说明桶从哪来：**代码里的 `serviceLevelObjectives`，不在 yml**。别再补回去。

2. **新建 `claw4j-app/src/test/java/io/github/claw4j/app/GenAiMetricBucketsTest.java`**：
   读真的 `application.yml`（`YamlPropertySourceLoader`，与 `ObservabilityConfigBindingTest` 同一写法，
   且同样要把 `systemEnvironment` 摘掉，否则 shell 里的 `.env` 会渗进绑定），断言这四条指标不再
   **要求**自动百分位桶、也不再配客户端分位数。

   锁的是**输入**（配置）而不是桶数：手搓一个 `DistributionSummary` 复现不出实机那 285 个桶
   （实测只 `publishPercentileHistogram()` 是 0 个桶、只给 SLO 是 12 个，两者相加不到 30），
   在单测里断言一个复现不出来的数字等于把猜测写进测试。后果由下面「验收」的实机抓取证明。

3. **`README-testing-capabilities.md` 的 L13 改两处**（按"README 只写现状"：不写票号、不写理由）：
   - 「桶不是到 60 为止…一路涨到 `+Inf`」那段改成实测结论：时长 12 个桶 + `+Inf`、token 14 个 + `+Inf`，
     并写清"200 多条桶 + `le` 到 4.2E18"是另一个状态；
   - token 表下面补一行现状：标准里的 `gen_ai.client.inference.usage.reasoning.output_tokens` 还没有，
     Spring AI 的 DeepSeek 客户端不给这个字段（`completion_tokens` 已含 reasoning，所以总额是准的）。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 四条指标（时长、首字等待、两条 token 分布）都不配 `percentiles-histogram` | `GenAiMetricBucketsTest#noGeneratedBucketsConfigured` | yml 里四条都在，断言会点名每一条键 | ✅ |
| 同样四条都不配客户端分位数 | `GenAiMetricBucketsTest#noClientSidePercentilesConfigured` | yml 里有 `percentiles` 两行 | ✅ |

四条指标放在同一个列表里遍历，是因为补测试时漏过一条：早先只写了三条断言，
`time_to_first_chunk` 在单测和实机两头都没覆盖（两轮都没走流式）。列表里少一条现在会红。

复核：2026-12-02 `./mvnw -o -pl claw4j-app -am test -Dtest=GenAiMetricBucketsTest` 2/2 绿；
反例跑过——把 `gen_ai.client.inference.time_to_first_chunk: true` 加回 yml，测试立刻点名那条键。

## 验收（实机）

实测（2026-12-02，`docs/acceptance/2026-12-02/metrics-buckets/`）：

| 抓取项 | 改前 `prometheus.txt` | 改后 `prometheus-after.txt` / `-stream.txt` |
| --- | --- | --- |
| `gen_ai_client_inference_duration_s_bucket` | **285** 条，`le` 到 `4.2273788502251054E18` | **13** 条：`0.01 / 0.025 / 0.05 / 0.1 / 0.25 / 0.5 / 1 / 2.5 / 5 / 10 / 30 / 60 / +Inf` |
| `gen_ai_client_inference_time_to_first_chunk_s_bucket` | 0 条（那两轮都没走流式） | **13** 条，同一组 `le`；实测首字落在 `le="30"` |
| `…operation_input_tokens…_token__bucket` | **276** 条，`le` 从 `1` 起步、后段跳到 `1e18` 量级 | **15** 条：`1 / 4 / 16 / … / 67108864 / +Inf` |
| `…operation_output_tokens…_token__bucket` | **276** 条 | **15** 条 |
| `quantile=` 序列 | 0 条 | 0 条（删掉 `percentiles` 前后都一样，它从来没生效过） |

改后那条时长指标一次模型调用 1.845 秒，计数落在 `le="2.5"`（此前落在 200 多个桶里的一两个）；
流式那一轮首字落在 `le="30"`、`claw4j.stream` 总耗时 25.9 秒。`histogram_quantile` 才有意义。

步骤：

1. 重启实例，发一轮**非缓存**问答（缓存命中时模型那一段不走，`gen_ai.client.inference.duration`
   根本不会出现——这一条先确认过再数桶，否则会把"没有指标"当成"桶是 0 个"）。
2. `curl -s 127.0.0.1:9090/actuator/prometheus | grep -c 'gen_ai_client_inference_duration_s_bucket{'`
   → **13**；`…operation_input_tokens…_bucket` → **15**（`baseUnit` 会把名字拼成
   `…_input_tokens__token__bucket`）。
3. 首字那条要先走一轮流式（`/api/chat/stream`）才会出现，同样 → **13**。
4. `./scripts/verify.sh` 全绿。

## 缺口

- **单测复现不出 285**：手搓 `DistributionSummary.builder(...).publishPercentileHistogram()` 是 0 个桶、
  只给 SLO 是 12 个，两者相加不到 30。生成那套桶的还有一层不在 builder 上，我没定死是哪一层
  （实机证明触发点确实是 `percentiles-histogram`：去掉它 285→13）。所以单测锁输入、实机证后果。
- **reasoning tokens 不发**：DeepSeek 返回 `completion_tokens_details.reasoning_tokens`（实测 27/29），
  但 Spring AI 2.0.2 的 `DeepSeekApi$Usage` record 只有四个字段、`Usage` 接口也没有对应 getter，
  `getNativeUsage()` 拿到的是同一个 record。回来时改
  `LlmContentObservationHandler#recordTokens` 那一处，与 `cache_read` 同形。归 ADR-0065 裁决 3。
- **`baseUnit("{token}")` 让 Prometheus 名字变成 `…__token__total`**：不改。OTLP 是主出口，
  那里 `{token}` 才是标准单位。
