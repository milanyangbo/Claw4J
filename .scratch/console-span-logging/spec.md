Status: resolved

# 一轮请求下来，控制台能看见 span

## Problem Statement

排障时要回答「这次 chat 跑了多久、调了哪个工具、检索命中几分」。这三样**都不在 logback 手里**：
日志里只有 MDC 的 traceId/spanId，span 名、耗时、属性全在 OTel SDK 里。

而出口只有两个，都得先配一个远端：OTLP（要 Jaeger 之类的后端）与 Langfuse（要两个 key）。
本机想看一眼，得先起一套后端——于是最多的一类调试动作，成本最高。

同时有两处埋点缺着：

- **embedding 一条 span 都没有**。装配那一侧自己 `new` 了 `BatchingEmbeddingModel`，
  没把容器里的 `ObservationRegistry` 传进 builder。这是现成的没接，不是要自研。
- **`claw4j.rag.retrieve` 有 `top_score` 却没有分数分布**，看不出「召回了一批低分的」
  还是「就一段、分数很高」。

## Solution

三块，各一小步；裁决与代价见 ADR-0054。

- **控制台出口**：`claw4j.observability.console-spans`（默认开），为真时挂
  `SimpleSpanProcessor(LoggingSpanExporter)`。`SinkConfiguredCondition` 从「配了远端」
  放宽成「控制台 / OTLP / Langfuse 三者任一」——否则「只想在控制台看」的部署会被判成没有出口，
  连 traceId 都不生成。
- **logback 接住它**：新增 `logback-spring.xml`，装 `SLF4JBridgeHandler`，
  给 exporter 那个 logger 单独挂一条 `SPAN_CONSOLE` appender。`LoggingSpanExporter` 走 JUL，
  不装桥就是每条 span 打两行 JUL 中文格式、绕开 logback 前缀。
- **两处埋点**：`ObservationRegistry` 传进 embedding 的 builder；检索 span 补
  `claw4j.rag.scores`（前 5 条分数）。

| 票 | 事 | 依赖 | 状态 |
| --- | --- | --- | --- |
| 01 | 控制台打 span 行（官方 `LoggingSpanExporter`）+ 补 embedding 与检索分数的埋点 | — | resolved |

## 不做什么

- **不写自己的 span 格式化器。** 要的样本形状是 `span: tool query_order [210ms] status=OK`，
  官方 exporter 打的是 OTLP 调试图，两者不是一回事——认了这个差价，换的是不再维护一个格式化器
  （ADR-0054 方案 B 的退场条件）。
- **不改 span 名去迎合样本。** `chat-client` → `spring_ai chat_client` 这种改名会同时改掉
  Jaeger 里已有的查询口径。
- **不补 `collection` 属性。** 单库部署，一张 `vector_store` 表，没有 collection 这个概念；
  不编一个假值。
- **不动 `application.yml` 的日志级别。**
- **默认开是有代价的**：一轮对话三十来条 span，日志量翻几倍。嫌吵设 `false`，
  代价是控制台上一条 span 都没有。这条记在 ADR-0054 的代价一节。
