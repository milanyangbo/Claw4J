# ADR-0054：控制台 span 出口用官方 LoggingSpanExporter，默认开

**日期**：2026-12-01
**状态**：accepted

## 背景

链路已经通了：一轮对话三十来条 span，进的进 Jaeger、进的进 Langfuse。但要看一眼「刚才那轮
谁慢」，仍然得起 Jaeger（或者配一个远端），而本机跑一遍验收并不总有这个条件。

于是提出一个诉求：控制台上直接看到 span 列表——名字、耗时、几个关键属性。

## 可选方案

前提一条：**logback 配置做不出这件事**。logback 只拿得到 MDC 里的 `traceId` / `spanId`
（`TraceIdMdcHandler` 放进去的），span 的名字、耗时、属性都在 OTel SDK 里，日志框架看不见。
所以出口必须挂在 `SdkTracerProvider` 上。

| 方案 | 形态 | 代价 |
| --- | --- | --- |
| A. 官方 `opentelemetry-exporter-logging` | `SimpleSpanProcessor.create(LoggingSpanExporter.create())`，一行挂上 | 输出是 OTLP 调试图：`'名字' : traceId spanId [tracer: …] AttributesMap{…}`，没有 `[210ms]` 这种耗时括注；它走 JUL，不经 logback |
| B. 自写 `SpanProcessor` | 格式化完全照想要的形状 | 约 60 行自己的代码，还要维护一份属性白名单（哪个 span 打哪些键） |
| C. 只在 Jaeger 里看 | 零改动 | 每次都要起后端、等批量导出，本机排障不现实 |

## 裁决

**用 A，默认开。**

1. 依赖 `io.opentelemetry:opentelemetry-exporter-logging`，版本由根 pom 的 `opentelemetry-bom`
   管（1.68.0，与现有 OTel 同一版）。
2. `claw4j.observability.console-spans` 默认 **true**：本机排障不该还要先改配置重启。
3. **控制台算一个出口**：`SinkConfiguredCondition` 从「配了 OTLP 或 Langfuse」放宽到
   「三个任一」。不放宽的话，「观测开着、一个远端都不配」这种最常见的本机起法会被判成没有出口，
   provider 不建，连 MDC 里的 `traceId` 都没有。
4. **JUL 桥要自己装**：exporter 走 `java.util.logging`，而 Boot 的 `LogbackLoggingSystem`
   里没有 `SLF4JBridge`（扫过字节码）。不装桥，输出由 JUL 自己的 `ConsoleHandler` 打到 stderr，
   两行中文格式、绕开 logback 的前缀与级别。装上之后 `logback-spring.xml` 里那条
   `SPAN_CONSOLE` appender 才能把它接成一行。**行首不再重复 traceId**：exporter 的正文开头就是
   `traceId spanId`，而外层 span 结束时 MDC 已恢复成空，放前缀会得到一对空方括号。

顺便补齐两处「代码有、没接上」的埋点，让样本里那几行有真实来源：

- 向量模型：`OpenAiEmbeddingModel.builder().observationRegistry(...)` 一直没调过，所以
  Jaeger 里一条 embedding span 都没有。这是 Spring AI 现成能力，只差递进去。
- 检索：`claw4j.rag.retrieve` 已有 `top_k` / `candidates` / `top_score`，补一条
  `claw4j.rag.scores`（前 5 段分数）。没有它，「截断到 top-k 时第二段是不是也差不多」看不出来。

## 代价

- **形状不是人读的最优解**：A 打的是 OTLP 调试图，属性是一整个 `AttributesMap{…}`，不是 `status=OK`
  这种简写。**而且它不打耗时**（实测 1.68.0 的输出只有 `名字 : traceId spanId INTERNAL [tracer: …]`），
  而「哪一段慢」正是最想看的那一项——要耗时只能走 B。这是选 A 最主要的代价。
- **日志量**：一轮对话三十来行，默认开意味着正式部署的控制台与日志文件都会涨。
  这是用户明确选择的默认值；嫌吵设 `console-spans=false`，远端出口不受影响。
- **多一层全局副作用**：`SLF4JBridgeHandler.install()` 会把**所有** JUL 日志改道到 logback。
  它只在控制台出口开着时装（条件跟 `console-spans`，不跟总开关），关闭时摘掉。
- **新依赖要联网 resolve 一次**：本仓库常年 `-o` 构建，1.68.0 落到本地 m2 之后才照常。

## 退场条件

出现下面任一条，改走 B（自写 `SpanProcessor`）或直接关掉这个出口：

- 日志量在真实部署里成为问题，而 `console-spans=false` 又让本机排障回到「必须起 Jaeger」；
- 需要按 span 类型挑属性（只打工具名与耗时，不打 `AttributesMap`），A 做不到；
- `opentelemetry-exporter-logging` 在后续版本退役（它在 OTel Java 里一直是边角构件，
  只有 `LoggingSpanExporter` 一个类在用）。
