# 17 成本配价、质量默认开、导出自监控、Prometheus 出口

**Status:** resolved

## 为什么

票 13–16 把指标**做出来了**，但三处「有代码、没数据」：`pricing` 段在
`application.yml` 里根本不存在（`gen_ai.usage.cost` 一个都不写）、
`quality.enabled` 默认 false（质量一条没跑）、导出丢弃没有任何计数
（OTel 队列满只在它自己的日志里说一句）。用户裁决（2026-11-30）：
前三项按行业标准处理；告警链路先不接，但把 Prometheus 出口在代码侧做好，
以后部署侧只加一条 scrape 就能用。

## 裁决

无需 ADR：配价与开关属于部署配置；导出计数是照 OTel SDK 自监控语义约定
（`otel.sdk.exporter.span.exported`）在 exporter 上包一层，不改任何公开契约。

不用 OTel 的 `BatchSpanProcessor#setMeterProvider` 自监控：它要一个 OTel
`MeterProvider`，而 OTel→Micrometer 的桥只有 `io.opentelemetry.contrib:
opentelemetry-micrometer-meter-provider:1.62.1-alpha`（基线 api 1.62，本仓钉 1.68），
为这件事再引一个 alpha 不划算。装饰器只做 spec 里允许的那件事：记
`exported` 与 `error.type`。

## 做什么

1. **配价**：`claw4j.observability.pricing` 写两个模型，单位 `$/1M tokens`。
   取 **峰时价**（DeepSeek 官方页 2026-11-30）：`deepseek-flash` 0.30 / 1.20、
   `deepseek-v4-pro` 1.32 / 3.96。峰时是北京时间 09:00–12:00、14:00–18:00 工作日——
   正好是这套系统的主要使用时段；谷时是它的一半，所以这个价对夜间调用偏高，
   **宁可高估**。缓存命中的输入价是 1/50，`costOf` 只有一档输入价，这条写在缺口里。
2. **质量默认开**：`quality.enabled` 默认改 `true`（1% 采样）。
   没有 utility 角色时跳过并计数（`claw4j.quality.skipped{name=no_judge}`），不报错。
3. **导出计数**：`ExportHealthSpanExporter` 包在两个 OTLP 出口外面，发
   `otel.sdk.exporter.span.exported`（Counter，`{span}`），标签
   `otel.component.type` / `otel.component.name`，失败时加 `error.type=rejected`
   （`CompletableResultCode` 不带原因，按 spec「无拒绝原因时用 rejected」）。
4. **Prometheus 出口**：加 `micrometer-registry-prometheus`，exposure 加 `prometheus`，
   端点 `/actuator/prometheus`。**不配 scrape、不做告警**——那是部署侧的事。

## TDD 用例清单

| 判什么行为 | 用例名 | 先红的样子 | 结果 |
| --- | --- | --- | --- |
| 导出成功记 `exported`，失败那份保持 0（不许带 `error.type`） | `GenAiMetricsTest#successIsCountedWithoutErrorType` | ❌ 现在没有任何 `otel.sdk.exporter.*` 指标 | ✅ |
| 导出失败记同一个计数器并带 `error.type=rejected` | `GenAiMetricsTest#failureIsCountedWithErrorType` | ❌ 同上 | ✅ |
| `flush` / `shutdown` 透传到底层 | `GenAiMetricsTest#flushAndShutdownDelegate` | ❌ 包装层漏一个就是退出前丢一批 | ✅ |
| 计的是 span 条数不是批次（一批 3 条就加 3） | `GenAiMetricsTest#countsSpansNotBatches` | ❌ 记批次会让「丢了多少条」少一个数量级 | ✅ |
| 没有注册表时整层退化成直通 | `GenAiMetricsTest#withoutRegistryItIsAPassthrough` | ❌ 包一层空壳等于给每次导出加一次无用的判断 | ✅ |
| `application.yml` 里的定价能绑进 `pricing` | `ObservabilityConfigBindingTest#pricingBindsFromApplicationYml` | ❌ yml 里没有 pricing 段，绑出来是空 map | ✅ |
| 不配也开质量评估（默认 true） | `ObservabilityConfigBindingTest#qualityIsOnByDefault` | ❌ yml 现在是 false | ✅ |
| actuator 暴露 `prometheus`，且注册表在 classpath | `ObservabilityConfigBindingTest#prometheusIsExposed` | ❌ exposure 只有 health,metrics | ✅ |
| 容器里有两个 `TaskExecutor` 时装配仍起得来（按名字取 `applicationTaskExecutor`） | `QualityEvaluationTest#wiringSurvivesTwoTaskExecutors` | ❌ 去掉 `@Qualifier` 时启动直接失败：`required a single bean, but 2 were found` | ✅ |

**为什么没另开测试文件**：`claw4j-agent` 的测试文件数正好卡在 20（门禁上限），
所以出口那五条并进了 `GenAiMetricsTest`——它本来就是"指标的名字与出口对不对"那一份。

**质量默认打开暴露的一个真事故（2026-11-30）**：把 `quality.enabled` 改 true 之后应用起不来——
`qualityEvaluation` 按**类型**取 `TaskExecutor`，而容器里 `applicationTaskExecutor` 与
`taskScheduler` 两个都实现了它，Spring 直接报 `required a single bean, but 2 were found`。
关着时这个 bean 根本不创建，所以以前从没触发。改法是按名字取（`@Qualifier("applicationTaskExecutor")`），
并补一条 `ApplicationContextRunner` 用例钉住：两个执行器同时在也必须起得来。反例验过（去掉 `@Qualifier` 即红）。

复核：2026-11-30 `./scripts/verify.sh` 全绿（失败 0 / 错误 0 / 跳过 0）。
反例验过两条：把 `ExportHealthSpanExporter.export` 里的 `increment(count)` 改成
`increment()`（恒 1），`countsSpansNotBatches` 红在期望 3 实得 1；把 yml 的
`quality.enabled` 改回 false，`qualityIsOnByDefault` 红。

## 缺口

- **缓存命中的输入价**：`costOf` 只有一档输入价，命中缓存的 token（1/50 价）与未命中
  按同一个价算，成本偏高。
- **队列满的丢弃仍不可见**：`BatchSpanProcessor` 队列满时只打 WARN，SDK 没有公开的
  丢弃计数接口（1.68 的 `javap` 里没有 `getSpansDropped`）。要精确数只能上 collector，
  看 `otelcol_exporter_*`——那也是行业里更常见的做法。
- **告警链路不做**：Prometheus 只到「能被抓」这一步。
- **本地 dev 库落后于当前迁移集**（不是本票的改动，是环境）：`public.flyway_schema_history` 里 11 条都在，
  但当前脚本要求 `claw4j_run.audit_event.source_sequence` 与 `claw4j_tool.tool_description` 两处它都没有。
  后果有两个：`GET /api/audit` 直接 500；每次启动要把 16 个工具描述重新翻一遍（译文表读不出来），
  于是**一轮问答在 `gen_ai.*` 上会多出 9 次模型调用**（2 次属于这一轮 + 9 次翻译）。
  这两件事都不该在没问过的情况下动（重建库是破坏性的）。
- **内部调用与用户流量混在同一组 `gen_ai.*` 计数里**：工具描述翻译、会话压缩这类内部调用
  也是真模型调用，会算进 token 与成本。看「成本涨了」时要知道有这个成分；
  要不要加个区分属性是另一件事，不在本票。
- **logs 出口没包同样的计数**：`otel.sdk.exporter.log.exported` 这条没做。质量事件那条
  出口默认是空的（`logs-endpoint` 没配），等真接了 collector 再包，与 span 那条同形。
