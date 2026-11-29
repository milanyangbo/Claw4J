# 11: 流式路径的链路断裂 —— 一轮裂成三条 trace，stream 上没有会话

**Status:** resolved

**What to build:** 让 `/api/chat/stream` 的一轮只产生**一条** trace，且 `claw4j.stream` 上也带
`session.id` / `user.id`。不改流式的线程模型（阻塞调用仍交给业务线程池）。

## 一、现状（2026-11-30 实测）

跑一轮 `/api/chat/stream`，Langfuse 里出现三条互不相干的 trace：

| trace | observation 数 | 带 session/user |
| --- | --- | --- |
| `http post /api/chat/stream` | 1 | 否 |
| `spring_ai chat_client` | 12 | **是**（baggage 在同步段通了） |
| `claw4j.stream` | 1 | 否 |

点开任何一条都看不全这一轮；根上也没有 input/output（Langfuse 的 trace 列表两列空着）。

## 二、根因（两条，各自独立）

1. **HTTP span 的 scope 没跟到业务线程。** `HttpChatChannel#stream` 明确把阻塞的
   `AgentPort#stream` 丢给 `claw4j-stream-*` 线程池（不占 Tomcat 线程，这是对的），但只传了
   消息与回调，没传「当前 observation」。worker 一开跑就是在裸线程上，`claw4j.stream` 于是自己
   成了根。
2. **`claw4j.stream` 只 `start()`，没有 `openScope()`。** 它下面的 `chat_client`（Spring AI 自己
   开的 observation）因此也成了根——第三段。这条即使修好第 1 条也还在，两处都得改。

## 三、方案

1. 通道层交接时抓 `ObservationRegistry#getCurrentObservation()`（此刻还在 servlet 线程、HTTP span 正
   是当前），在 worker 里 `openScope()`，`try-with-resources` 关闭。没有观测时取到 null，用
   `Observation.Scope.NOOP` 顶上——关掉观测不能因此多一层开销。
2. **刻意不把 `claw4j.stream` 设成 `chat_client` 的父。** 试过：父一变，
   `LlmContentObservationHandler` 里「把用户原话写到根上」那一手取的是「当前 span」，于是 input
   落到 stream 上，真正那条 HTTP 根反而空了——这正是票 09 踩过的坑①的另一种形态。两者都挂在
   HTTP 之下做兄弟，各自看各自的。
3. `claw4j.stream` 显式写 `session.id` / `user.id`：它建在 ChatClient 之前，那时还没人往 baggage
   里放值。

### 为什么不用 `ContextPropagatingTaskDecorator`

它是这个问题的「标准答案」，但本仓用不了：它靠 `ContextRegistry` 里注册的 `ThreadLocalAccessor`
搬运 ThreadLocal，而 **Boot 4.1.2 的 jar 里没有注册任何 accessor**（逐个 jar 查过，`ThreadLocalAccessor`
零命中；`micrometer-tracing` 虽然带了 `ObservationAwareSpanThreadLocalAccessor`，但要有人把它注册
进去）。装一个没有 accessor 的 decorator 是空转——线程池照旧什么都不带，且不报错。
要真用这条路，得先自己注册 accessor 并保证 tracer 是 bean；本票按最小改动做手工交接，等哪天
接入 Reactor 全局传播时再统一。

## 四、TDD 用例清单

| 判什么行为 | 用例名 | 结果 |
| --- | --- | --- |
| 控制器还在 HTTP span 的 scope 里交活，业务线程上 `getCurrentObservation()` 就是它 | `HttpChatChannelTest#theHttpObservationReachesTheStreamWorker` | ✅ |

复核：2026-11-30 `./mvnw -o clean verify` 全绿。

端到端判据（必须三条同时成立）：
1. 一轮流式只出现**一条** trace；
2. 根（`http post /api/chat/stream`）上有 `langfuse.observation.input/output`；
3. `claw4j.stream` 上有 `session.id` 与 `user.id`。

## 五、缺口

- **Reactor 侧的上下文传播仍未接**：现在靠「一进线程池就设一次当前 span」，链上再开新线程
  （比如工具内部再起异步）还是断。真要根治得注册 accessor + 开 `Hooks.enableAutomaticContextPropagation`，
  属另一件事。
- `claw4j.stream` 与 `chat_client` 是兄弟而非父子：如果将来要「stream 罩住整段模型调用」的观感，
  得先让「根上写 input/output」不再依赖「当前 span」，那是 handler 层的另一张票。

## 六、落地记录（2026-11-30）

- `HttpChatChannel`：新增 `ObservationRegistry` 字段与四参构造（旧两参/三参构造保留，传 `NOOP`）；
  `stream()` 在 `execute` 之前抓父 observation，worker 里 `try (Scope)` 包住整段。
- `HttpChannelAutoConfiguration`：注入 `ObjectProvider<ObservationRegistry>`，没有时用 `NOOP`。
- `ChatClientAgentPort#streamInLane`：`claw4j.stream` 启动时写 `session.id` / `user.id`，并注明
  为什么不 `openScope`。
- 测试：`HttpChatChannelTest` 17 → 18 条，未新增测试文件。

**端到端实测（2026-11-30，langfuse-lite）**：一轮 `/api/chat/stream` 现在是**一条 trace、14 个
observation**：

```
trace · user sf1 · session claw4j:user:sf1:http:http:sf1 · 14 obs · 9003 tokens
└─ SPAN  http post /api/chat/stream
   ├─ SPAN  claw4j.stream
   └─ SPAN  spring_ai chat_client
      └─ …8 个 advisor… → GENERATION chat deepseek-flash
```

根上 `input=用一句话说明你能做什么`、`output=` 整段回答；`claw4j.stream` 上 `user_id=sf1`、
`session_id=…`。修复前三段各成一条 trace、根上两列空着。

**顺带记录一次偶发**：全量验证里 `SlackFlowTest` 失败过一次（模型绕圈撞上工具循环上限，
回的是「这一步做了太多次」而不是 128400），单独重跑通过——真模型用例的波动，与本票改动无关。
