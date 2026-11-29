# ADR-0044：reactor 链的上下文传播用官方 reactor-3.1，OTel 升到 1.68

**日期**：2026-11-30
**状态**：accepted

## 背景

票 11 修好了流式入口的链路（一轮一条 trace），但留了一个缺口：链路进线程池之后**再起新线程**
（reactor 的 `publishOn` / `subscribeOn` / `flatMap`，以及工具内部的异步）就断——因为当时只是
「一进线程池设一次当前 span」，没有接管 Reactor 的 operator 链。

用户对这一条的裁决很明确：**用官方的标准库能力，不要自己装配一套。** 判据不是「有没有引入 jar」，
而是「要不要我写传播实现或装配逻辑」——要写，就是变相自研。

## 可选方案

| 方案 | 形态 | 代价 |
| --- | --- | --- |
| A. `io.opentelemetry.instrumentation:opentelemetry-reactor-3.1` | `ContextPropagationOperator.create().registerOnEachOperator()`，一行 | 整条 2.x 线只有 `-alpha`（118 个版本，最新 2.34.0-alpha）；要求 `opentelemetry-api 1.68.0` |
| B. Reactor `Hooks.enableAutomaticContextPropagation()` + Micrometer accessor | 稳定 API + 现成 accessor，但要自己 `loadThreadLocalAccessors()`、绑 registry、手动注册 tracing 的两个 accessor | 5 行装配；搬的是 Micrometer 的 observation，不是 OTel `Context`；此前已踩过 `BaggageManager` 为 NOOP 的坑 |

B 之所以被判为「变相自研」，依据是逐 jar 扫字节码的结果：`loadThreadLocalAccessors()` 在
Spring Framework 与 Boot 4.1.2 的**全部 jar 里零调用**，Boot 4 也没有 Boot 3 的
`ContextPropagationAutoConfiguration`。也就是说这套东西没有任何自动装配，必须我们一行行接。

## 裁决

**用 A。**

1. 根 `pom.xml` 的 `opentelemetry.version` 从 `1.49.0` 升到 `1.68.0`——该库的编译基线就是 1.68，
   而 BOM 会把 api 压回 1.49，不升就是「用 1.68 编译、跑 1.49」，不可接受。
2. `claw4j-agent` 引入 `opentelemetry-reactor-3.1:2.34.0-alpha`。
3. `ObservabilityAutoConfiguration` 在观测开启时 `registerOnEachOperator()`，关闭时 `resetOnEachOperator()`。
4. 不同时开 `Hooks.enableAutomaticContextPropagation()`：两套都用 `Hooks.onEachOperator`，会叠加两层 wrapper。

## 证据

- 用 `/tmp/otel-probe`（2.34.0-alpha + api 1.68.0 + reactor 3.8.8）实测三场景：
  - 注册前，`subscribeOn(boundedElastic)`：子 span 的 parent 为空，且与父是**两条 trace**
    （`d5785182` vs `9514c5e4`）——复现了缺口；
  - `registerOnEachOperator()` 后：同一条 trace `115a62c7`，子 span 的 parent 正是父 `3f4d7af3`；
  - 工具内部 `new Thread`：仍断开——官方库只覆盖 reactor 的 operator 链，这条写进缺口，不假装解决。
- 用 `-Dopentelemetry.version=1.68.0` 跑现有 `ObservabilityTest`（26 条）与 `TraceExportTest`（7 条），
  全绿：`micrometer-tracing-bridge-otel 1.5.6` 与 OTLP exporter 在 1.68 上没有破坏。

## 代价

1. **alpha 版本线**。最后一个稳定版是 `0.16.1`（2021-02-12），编译基线 `opentelemetry-api 0.16.0`，
   与 1.68 差一个大版本，不可用——所以「换一个稳定的版本」这个选项在事实上不存在。
   接受 alpha 的理由：它只承诺「API 可能变」，不承诺「功能不可靠」；本仓只调用
   `create` / `registerOnEachOperator` / `resetOnEachOperator` 三个方法，变化面小到一行可改。
2. 净增 7 个 jar：`opentelemetry-reactor-3.1`、`instrumentation-api`、`api-incubator`、`semconv`、
   `instrumentation-api-incubator`、`annotations-support`、`semconv-incubating`。无 native / JNA，
   不引入第二条导出通道。
3. 升 BOM 影响全部 OTel 依赖（api / sdk / exporter / semconv），由现有 26+7 条测试兜底。

## 不为它做的事

- **裸线程与第三方线程池**（工具内部 `new Thread`、MCP 客户端自己的池）仍然断。官方库只 hook reactor，
  要覆盖得用 `Context.wrap(Runnable)` 或包装 Executor——另开票，本票不顺手做。

## 退场条件

出现任一条，回到方案 B 或等官方稳定版：

1. 官方发布非 alpha 的 reactor library instrumentation；
2. 连续两个版本出现 Context 传播回归（子 span 的 parent 丢失）；
3. 升级该库或 OTel BOM 破坏现有 `ObservabilityTest` / `TraceExportTest`，且无法在一处适配；
4. `ContextPropagationOperator` 的三个方法中任一个发生不兼容变更，且改动超过一行。
