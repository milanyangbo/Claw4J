# 12: reactor 链上的上下文传播 —— 用官方 opentelemetry-reactor-3.1，不再自己拼装

**Status:** resolved

**What to build:** 让 reactor 链（流式 Flux、工具循环里的异步算子）跨线程之后，新建的 span 仍挂回原 trace。
**用官方库的开箱 API，不写自己的传播实现、不自己装配 accessor。**

## 一、对照表

| OpenTelemetry 那条机制 | 我们现在 | 差在哪 | 改哪边 |
| --- | --- | --- | --- |
| `opentelemetry-reactor-3.1` 的 `ContextPropagationOperator.create().registerOnEachOperator()`（官方 library instrumentation，README 就这两行） | 票 11 在通道层手动抓 observation、worker 里 `openScope()` | 只覆盖「进线程池那一次」，链上再起线程就断；没有接管 reactor 的 `onEachOperator` | 引官方库 + 一行注册 |
| 该库要求 `opentelemetry-api 1.68.0` | 根 pom 的 BOM 钉 `1.49.0` | 版本线差 19 个小版本，BOM 会把 api 压回 1.49，与用 1.68 编译的库不匹配 | 升 BOM 到 `1.68.0` |

## 二、为什么不是 Micrometer 那套（我先走过，撤回）

`Hooks.enableAutomaticContextPropagation()` + `ThreadLocalAccessor` 同样能做，实现类也都是现成的
（`ObservationThreadLocalAccessor` 还带 SPI 声明）。但它不是「能力」而是「零件」：

- `loadThreadLocalAccessors()` 在 Spring Framework 与 Boot 4.1.2 的**全部 jar 里零调用**（逐 jar 扫字节码确认），
  Boot 4 也没有 Boot 3 那个 `ContextPropagationAutoConfiguration`；
- 于是要自己绑 registry、手动注册 `ObservationAwareSpanThreadLocalAccessor` / `Baggage` 两个 accessor、再开 Hooks
  —— 这就是变相自研；
- 且它搬的是 Micrometer 的 observation，不是 OTel 的 `Context.current()`，最终能不能让 OTel span 挂回去还得再证一遍。

官方 reactor 库直接传 OTel Context，交给它。

## 三、实测（/tmp/otel-probe：2.34.0-alpha + api 1.68.0 + reactor 3.8.8）

| 场景 | child 的 parent | 判定 |
| --- | --- | --- |
| 注册前：`Mono.fromCallable(...).subscribeOn(boundedElastic)` | 空，且是另一条 trace（`d5785182` vs `9514c5e4`） | 断链复现 |
| `registerOnEachOperator()` 之后 | `3f4d7af3`，与父同一条 trace `115a62c7` | **连上** |
| 工具内部 `new Thread` | 空，另一条 trace | 仍断（官方库只覆盖 reactor 链，写进缺口） |

另：用 `-Dopentelemetry.version=1.68.0` 跑现有 `ObservabilityTest`（26 条）与 `TraceExportTest`（7 条），
**全绿**——`micrometer-tracing-bridge-otel 1.5.6` 与 OTLP exporter 在 1.68 上没有破坏。

## 四、四道筛（AGENTS.md）

1. **使用面**：OpenTelemetry 官方项目，Apache-2.0，2672★。官方项目不按星数判，按发布节奏判。
2. **维护面**：v2.34.0（2026-11-18）、v2.33.1（2026-10-26）、v2.33.0（2026-10-23），近 12 个月多次发版。
3. **代价**：净增 7 个 jar —— `opentelemetry-reactor-3.1`、`instrumentation-api`、`api-incubator`、
   `semconv`、`instrumentation-api-incubator`、`annotations-support`、`semconv-incubating`；
   无 native / JNA，不引入第二条同类通道（导出仍走我们那两条出口）。
4. **能否表达我们的约束**：它只做 Context 传播，不采集、不导出、不改 span 名字与属性，约束成立。

**需要人拍的一点**：这条 product line **从 0.16.1 之后全是 `-alpha`**（118 个版本里最新 2.34.0-alpha）。
这是 OTel library instrumentation 的发布惯例，但事实就是 alpha，要写进 ADR 的代价里。

**2026-11-30 复核「有没有稳定版」**：`io.opentelemetry.instrumentation` 下 142 个 artifact 里
reactor 只有这一个；最后一个非 alpha 是 **0.16.1，2021-02-12**，编译基线 `opentelemetry-api 0.16.0`
（与 1.68 差一个大版本，API 完全不同）——**不存在可用的稳定版**。裁决：接受 alpha，理由与退场条件见
ADR-0044。

## 五、方案

1. 根 `pom.xml`：`opentelemetry.version` `1.49.0` → `1.68.0`（BOM 统管 api/sdk/exporter）。
2. `claw4j-agent/pom.xml`：加 `io.opentelemetry.instrumentation:opentelemetry-reactor-3.1:2.34.0-alpha`。
3. `ObservabilityAutoConfiguration`：观测开启且 provider 存在时
   `ContextPropagationOperator.create().registerOnEachOperator()`；`FlushOnShutdown` 关闭时
   `resetOnEachOperator()`。**不**同时开 `Hooks.enableAutomaticContextPropagation()`——两层 wrapper 会叠加。
4. 票 11 的手动 `openScope` **先不动**：等第 3 步实测通过后再评估是否删除；删要单独一条用例，不能顺手删。
5. `ContextPropagationOperator` 是全局 hook，注册后对所有 reactor 链生效——所以必须与观测开关同生共死，
   关观测时不注册（零开销）。

## 六、TDD 用例清单

| 判什么行为 | 用例名 | 结果 |
| --- | --- | --- |
| reactor 跨线程后新建的 span 挂回父 span | `ReactorPropagationTest#spanOnBoundedElasticKeepsParent` | ✅ |
| `resetOnEachOperator()` 能回到未注册状态，不让全局 hook 泄漏到别的用例 | `ReactorPropagationTest#resetRestoresBrokenPropagation` | ✅ |

复核：2026-11-30 `./mvnw -o clean verify` 全绿（11 个模块）；`ReactorPropagationTest` 2/2。

**测试放哪（已评估）**：新建 `ReactorPropagationTest`（agent 第 17 个文件）。`ObservabilityTest` 已
26/26，塞不进去；而它测的是「跨线程上下文传播」这一独立能力，不属于 observation handler。文件数
16→17，比 `testing.md` 的 14 多 3 个——前 2 个是历史既超，本次不趁机整理其他文件。

## 七、缺口（不勾进验收）

- **裸线程 / 第三方线程池仍然断**（实测第三条）：官方库只 hook reactor 的 operator，工具内部
  `new Thread`、MCP 客户端自己的线程池都覆盖不到。要覆盖得用 `Context.wrap(Runnable)` 或包装 Executor，
  是另一张票，本票不做也不假装做到。
- alpha 线：升级时要看 release note；退场条件写进 ADR。

## 八、裁决

**需要 ADR**（`docs/adr/`）：升 OTel 版本线 + 引入 alpha 依赖，影响全部导出链路，属于「代价与退场条件
要留档」的决定。**已写：`docs/adr/0044-reactor-context-propagation.md`**，含：为什么必须 1.68（库的编译基线）、
为什么接受 alpha（稳定版停在 2021 年的 0.16.1，基线 api 0.16.0，不可用）、退场条件
（官方出稳定版 / 连续两个版本出 Context 传播回归 / 升级破坏现有测试）。

## 九、落地记录（2026-11-30）

- 根 `pom.xml`：`opentelemetry.version` 1.49.0 → **1.68.0**；新增 `opentelemetry-instrumentation.version=2.34.0-alpha`。
- `claw4j-agent/pom.xml`：加 `io.opentelemetry.instrumentation:opentelemetry-reactor-3.1`。
- `ObservabilityAutoConfiguration`：新增 `reactorContextPropagation` bean（条件与 provider 相同），内部类
  构造时 `registerOnEachOperator()`、`close()` 时 `resetOnEachOperator()`；启动日志一行
  「reactor 上下文传播已开」。
- 测试：新建 `ReactorPropagationTest`（2 条），agent 测试文件 16 → 17。
- 文档：`README-capability-tests.md` 新增 **L12**，类表与一页速查同步；ADR-0044。

**端到端（2026-11-30，双出口）**：

- 启动日志两行都在：`observation 已接到 OTel（bridge 1.5.6）`、`reactor 上下文传播已开`。
- `/api/chat/stream` 一轮：**一条 trace、14 个 observation、14/14 带 `user.id` 与 `session.id`**；
  根上 `input=用一句话说明你能做什么`、`output=` 整段回答——与票 11 修复后一致，**无回归**。
- Jaeger 侧同一轮同步问答 24 个 span，1.68 的 exporter 正常。

**一句实话**：端到端没有「新增收益」可看——现有代码路径里没有「reactor 链上再起线程」的场景，
所以 span 数与修复前一样。真正证明传播生效的是单测与 ADR 里的探针（注册前两条 trace、注册后同一条），
不是 e2e。这一点写进 L12 的判据里，避免以后拿「e2e 正常」当这条能力的证据。
