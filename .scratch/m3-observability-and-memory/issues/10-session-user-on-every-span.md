# 10: session/user 落到每一个 span —— 换成 OTel 标准名，并逐 span 传播

**Status:** resolved

**What to build:** 把 `session.id` 与 `user.id` 写到**每一条 span** 上（现在只有根 span 有），
键名从 Langfuse 私有键换成 OTel 语义约定名。不改埋点来源，不新增配置项。

## 一、标准依据（2026-11-30 核实）

| 事实 | 出处 |
| --- | --- |
| `session.id` 存在，状态 Development（opt-in），`string` | OTel 语义约定 `general/session` |
| **标准原文要求逐 span 携带**：「Each Session is assigned a unique identifier, which is included as an attribute in the **Logs, Events, and Spans** generated during the Session's lifecycle」 | 同上 |
| `user.id` 存在，状态 Development，`string` | OTel 语义约定 registry `user` 命名空间 |
| `gen_ai.conversation.id` **已 deprecated**，定义迁到 `open-telemetry/semantic-conventions-genai` | registry `gen-ai` 页 |

所以「补到每一个 span」不是我发明的做法，是 session 语义约定本身的要求；键名该用 `session.id` /
`user.id`，不是 `langfuse.session.id` / `langfuse.user.id`。Langfuse 对这两组键都认（它的映射表里
`session.id`、`user.id` 都是合法来源），换标准名不丢功能，顺带让 Jaeger 那边也能按人和会话看。

## 二、现状（实测）

- `355e9888…` 那条链路：25 个 observation，**1 个**带 user/session（根）；
- 全库 191 个 observation，**4 个**带（4 轮问答的根）。
- 后果：按 user 筛 observation 只命中根；模型调用与工具调用的成本/耗时没法归到人。

## 三、方案

1. **改名**：`langfuse.session.id` → `session.id`，`langfuse.user.id` → `user.id`。根 span 照旧直接写；
   `langfuse.observation.type/input/output` 保持不变（这三项没有对应的标准键，Langfuse 私有是对的）。
2. **逐 span 传播用 Baggage，不用 ThreadLocal**：`ThreadLocal` 在 reactor / 线程池上会丢，
   表现是「同步路径看着都对、流式那条全是空」——这正是这一票要避免的失败姿势。
   - `ChatClient` 的 `onScopeOpened`：把两个值放进 OTel `Baggage` 并 `makeCurrent()`，`onScopeClosed` 关掉；
   - 挂一个 `SpanProcessor`：`onStart` 从 `parentContext` 的 baggage 读出两个键、写成 span 属性。
     于是**之后创建的每一条 span**（advisor、模型、工具、RAG、MCP）自动都带。
3. `chat_client` 自己与根 span 在 baggage 生效**之前**就已 start，拿不到处理器那份，所以这两处显式写。

### 先找现成的

| 候选 | 结论 |
| --- | --- |
| `io.opentelemetry.contrib:opentelemetry-baggage-processor` | 官方有，但本仓没有这条依赖线；为一个「读 baggage、写属性」十几行的类引一个 contrib 构件与它自己的版本矩阵，不划算。**记录在此，不引**。 |
| Micrometer 的 `BaggageManager` | 能用，但它底下也是同一个 OTel baggage，多绕一层；处理器侧仍要 OTel API 读 context。直接用 OTel API。 |

### 裁决

**no ADR needed**：只改属性键名 + 加一个无状态的 SpanProcessor，不新增配置项、不改公开契约、
不动导出通道。隐私口径不变：`user.id` 用的是 `Principal.userId`（假名），与现在 `claw4j.user` 同源。

## 四、TDD 用例清单

| 判什么行为 | 用例名 | 结果 |
| --- | --- | --- |
| 根 span 上的会话与用户是**标准名**（`session.id` / `user.id`），不是 `langfuse.*` | `ObservabilityTest#queryAndAnswerLandOnRootSpan` | ✅ |
| 树里**每一层**都带：generation 与 tool 上都能读到 `session.id` / `user.id`（靠 baggage + SpanProcessor，不是逐层手写） | `ObservabilityTest#langfuseAttributesOnlyWhenEnabled` | ✅ |

复核：2026-11-30 `./mvnw -o clean verify` 全绿。

端到端（langfuse-lite，双出口）：一轮带工具的同步问答 **24 个 observation，24 个带 user、24 个带 session**
（改造前同规模是 1/25）。

## 五、缺口（不勾进验收）

- **异步/流式路径的 baggage 传播没有单独验**：端到端跑过同步路径与工具循环；流式要另跑
  `/api/chat/stream` 并确认 `claw4j.stream` 那条 span 上也带。归本票的后续动作。
- ~~baggage 会跨进程传播~~ **已解决**：`OtelBaggageManager` 的 `remoteFields` 传空列表，
  这两个键只在本进程内传播，出站请求不带 `baggage` 头。接外部 MCP 时若要反过来（需要跨服务关联），
  再把键注册进 `remoteFields`，并按合规口径评估。

## 六、落地记录（2026-11-30）

- 键名：`session.id` / `user.id`。`LlmContentObservationHandler` 里常量从 `LF_SESSION` / `LF_USER`
  改名为 `ATTR_SESSION` / `ATTR_USER_ID`；根与 `chat_client` 显式写。
- 新增 `SessionBaggageSpanProcessor`：`onStart` 读 `Baggage.fromContext(parentContext)`，
  两个键有值就写成 span 属性；`onEnd` 什么都不做。
- 装配：`sdkTracerProvider` 里恒挂这个处理器（不随 Langfuse 开关变——标准属性对 Jaeger 同样有用）。

**第一版没生效，根因不在以为的地方**：`OtelTracer` 用的是三参构造，底下 `BaggageManager` 是 NOOP，
于是 `createBaggageInScope` 一点效果都没有，也不报错。症状很迷惑——根与 `chat_client` 上有值
（那两处是显式写的），再往下一层全空。判据是把 baggage 的两个来源都打出来：`parentContext` 里
空（`dbg.parent.empty=true`）、`Baggage.current()` 也空，才指向构造方式而不是传播。
换成四参 `(tracer, context, eventPublisher, baggageManager)` 后 26 条全绿。
**教训**：`Baggage.NOOP` 与 `ObservationRegistry.NOOP` 是同一种坑——空实现不报错，
只能靠「哪一层开始不对」倒推。
