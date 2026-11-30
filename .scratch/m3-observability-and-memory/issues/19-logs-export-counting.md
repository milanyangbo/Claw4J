# 19 logs 出口也包一层导出计数

**Status:** resolved

## 为什么

票 17 的缺口：span 出口包了 `ExportHealthSpanExporter`（`otel.sdk.exporter.span.exported`），
logs 出口没有对应的一份。质量分数那条事件走的就是 logs（`OtlpHttpLogRecordExporter` →
`BatchLogRecordProcessor`），发不出去时只在 SDK 自己的日志里留一句 WARN——
看板上「这一小时没有分数」和「分数全丢了」长得一样。

用户裁决（2026-11-30）：可以，与 span 那份对称补上。

## 裁决

**无需 ADR**：照票 17 的装饰器同形再写一份，指标名换成语义约定里对应那条，
不改任何公开契约、不加依赖；删掉即回退成直连导出器。

## 事实

- **先找现成的（2026-11-30 查证）**：OTel SDK 1.68 自带自监控钩子
  （`SdkLoggerProviderBuilder#setMeterProvider(Supplier<MeterProvider>)`，`javap` 有），开了它
  SDK 自己就发 `otel.sdk.exporter.log.exported` 那一套。不用它的理由与票 17 对 span 的决定同一条：
  它要一个 **OTel** `MeterProvider`，而 OTel→Micrometer 只有
  `io.opentelemetry.contrib:opentelemetry-micrometer-meter-provider:1.62.1-alpha`，本仓钉 1.68，
  为这件事再引一个 alpha 不划算。于是在 exporter 上包一层，只做 spec 允许的那件事。
- 名称与单位来自 OTel semconv 的 SDK 自监控条目：`otel.sdk.exporter.log.exported`
  （Counter，单位 `{log_record}`），与 `otel.sdk.exporter.span.exported`（`{span}`）成对；
  失败 MUST 带 `error.type`，成功 MUST NOT 带；无拒绝原因时用 `rejected`
  （`CompletableResultCode` 不带原因，与 span 同一处理）。
- `ObservabilityAutoConfiguration#sdkLoggerProvider` 现在直接把 `OtlpHttpLogRecordExporter`
  塞进 `BatchLogRecordProcessor`，一个数都不记。
- 这个 provider 由 `LogsConfiguredCondition` 守着：没配 `logs-endpoint` 就不创建。

## 做什么

1. 把两个出口**共用**的计数规则抽成 `ExportHealth`（一对计数器 + `record(result, count)`）：
   按**条数**计、只在最终结果上计一次（重试由 exporter 内部完成，中间失败不记）、
   失败带 `error.type=rejected`、成功不许带。两个装饰器于是只剩类型适配与各自的指标名。
2. 标签 `otel.component.type=otlp_http_log_record_exporter`、
   `otel.component.name=otlp_http_log_record_exporter/0`；失败带 `error.type=rejected`。
3. `sdkLoggerProvider` 里用它包住 `OtlpHttpLogRecordExporter`；没有 `MeterRegistry` 时直通。

## TDD 用例清单

| 判什么行为 | 用例名 | 先红的样子 | 结果 |
| --- | --- | --- | --- |
| 导出成功记 `exported`，失败那份保持 0（不许带 `error.type`） | `GenAiMetricsTest#logExportIsCountedWithoutErrorType` | ❌ 现在没有任何 `otel.sdk.exporter.log.*` 指标 | ✅ |
| 导出失败记同一个计数器并带 `error.type=rejected` | `GenAiMetricsTest#logExportFailureCarriesErrorType` | ❌ 同上 | ✅ |
| 计的是 log record 条数不是批次（一批 3 条就加 3） | `GenAiMetricsTest#logExportCountsRecordsNotBatches` | ❌ 记批次会让「丢了多少条」少一个数量级 | ✅ |
| 没有注册表时整层退化成直通 | `GenAiMetricsTest#logExportWithoutRegistryIsPassthrough` | ❌ 空壳层等于给每次导出加一次无用判断 | ✅ |

并进 `GenAiMetricsTest`（票 17 那五条就在这里），不新开测试文件。

复核：2026-11-30 `./mvnw -o -pl claw4j-agent -am test -Dtest=GenAiMetricsTest`
全绿（15 run / 0 failure / 0 error），`./scripts/verify.sh` 全绿
（失败 0 / 错误 0 / 跳过 0）；反例验过一条——把 `succeeded.increment(count)` 改成
`increment()`（恒 1），`logExportCountsRecordsNotBatches` 红在期望 3.0。

**2026-11-30 代码评审后补的**：评审指出两条——(a) 票面没有上游检索记录，补进了「事实」第 1 条；
(b) 两个装饰器（span / logs）几乎逐字重复，于是把计数规则抽成 `ExportHealth`，
`ExportHealthSpanExporter` 与 `ExportHealthLogRecordExporter` 各自只剩类型适配（`wrap` / `export` / `flush` / `shutdown` 四处委托，后两个是接口要求，省不掉）。
重构后 `GenAiMetricsTest` 15 条仍全绿（span 那 5 条与 logs 那 4 条都没动断言）。
**第二次复评**又指出 `create(meters, metric, unit, componentType, componentName, description)`
是 Data Clump（三个字符串每 signal 一起走、位置互换编译器不报），于是把它们收进
`ExportHealth.Signal` 枚举：一条 signal 的名字 / 单位 / component.type / 描述只写一处，
`create(meters, signal, componentName)` 三个参数。

**一处踩坑记在这里**：`-pl claw4j-agent` 不带 `-am` 时，`claw4j-model` 从 `~/.m2` 的旧 jar 解析，
`LlmContentObservationHandler` 找不到 `ModelReasoning`，6 条老用例报 `NoClassDefFoundError`。
这是本地仓库过期、不是代码问题；跑单模块测试一律带 `-am`。

## 缺口

- **指标本身的存在性依赖配置**：没配 `logs-endpoint` 时这个 provider 不存在，指标也不存在。
  告警规则不能写「absent 即故障」，要写「有日志出口时 `error.type=rejected` 的速率」。
- **队列满的丢弃仍不可见**：与 span 那条同因——`BatchLogRecordProcessor` 队列满只打 WARN，
  SDK 没有公开的丢弃计数接口。要精确数只能上 collector 看 `otelcol_*`。
- **partial success 会被算成成功**：OTLP 允许「服务端收下了但拒了一部分」
  （`rejected_log_records`），而 `OtlpHttpLogRecordExporter` 对这种情况返回的
  `CompletableResultCode` 仍是成功，于是被记进 `exported` 那一份、不带 `error.type`——
  semconv 要求这种记录 MUST 计入失败。「丢了一部分分数」依然看不见。要修得读 exporter 的
  响应体，`CompletableResultCode` 不带这个信息，不在本票范围。
