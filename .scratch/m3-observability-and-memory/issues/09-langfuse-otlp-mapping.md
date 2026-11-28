# 09: 接 Langfuse —— OTLP 双出口 + `langfuse.*` 属性映射

**Status:** resolved

**What to build:** 让同一批 span 除了 Jaeger 之外再送一份给 Langfuse，并在 span 上补齐 Langfuse 认的属性
（observation 类型、input/output、session/user）。**不新增埋点层**：span 仍全部由 Spring AI 的 observation 产出，
这一票只加「往哪儿再送一份」和「Langfuse 认的键叫什么」。

## 一、参考信息核实（2026-11-29）

用户提的四条，逐条核过：

| 说法 | 结论 | 依据 |
| --- | --- | --- |
| Langfuse 与 Spring AI 结合更深入，在 Spring AI Alibaba 生态里是官方推荐/首选 | **部分成立** | `alibaba/spring-ai-alibaba` 确有 `examples/documentation/.../observability/LangfuseObservabilityExample.java`、`application-langfuse.yml`、Maven profile `langfuse`；另有 `SpringAiAlibabaChatModelObservationConvention` 直接把 `langfuse.observation.input/output` 写进 KeyValues。但这是**示例 + starter**，不是「唯一官方推荐」——Langfuse 自己的 Spring AI 集成文档走的是通用 OTel 导出，与我们现有路子一致。 |
| 社区实践丰富，覆盖基础配置到工具链追踪 | 成立 | Langfuse 有专门页 `integrations/frameworks/spring-ai`，依赖、`application.yml`、ObservationFilter 三段齐全。 |
| 坑①：在 Spring AI span 之上自建父 span，trace 级 input/output 为空（Langfuse 只从根 span 读） | **成立，且正好打中我们** | v4 的 trace input/output 取**根 observation** 的 input/output；`langfuse.trace.input/output` 已废弃。我们的根 span 是 Boot 的 `http post /api/chat`，上面没有这两项 → 会原样复现这个坑。 |
| 坑②：generation span 的 input/output 默认 null，要额外 ObservationFilter 显式设 | 成立 | Spring AI 的 observation 只把内容放 context，不写成 span 属性；Langfuse 文档明说没有 filter 就是 null。我们的 `claw4j.prompt` 是自家键，Langfuse 不认。 |

**本机实测（不是读文档得出的）**：起 `langfuse-lite`（0.1.1，内核 4.83.0，`http://localhost:3000`），
手工 POST 一条 OTLP/JSON，根 span 挂 `langfuse.observation.input/output` + session/user，子 span 挂
`type=generation` + `gen_ai.usage.*`：

```
trace id 8ceb9dd1…  ·  user u-probe  ·  session conv-probe-1  ·  2 observations  ·  165 tokens
└─ SPAN  http post /api/chat
   └─ GENERATION  chat deepseek-flash  deepseek-flash  120→45 tok

name                 type        input                           output
http post /api/chat  SPAN        帮我看下上周的成交额                      上周华东成交额 1234 万
chat deepseek-flash  GENERATION  [SYSTEM] 你是谁 [USER] 帮我看下上周的成交额  上周华东成交额 1234 万
```

即：**根 observation 的 input/output 就是 trace 级 input/output**；`type`、`gen_ai.request.model`、
`gen_ai.usage.*` 都被直接认。方案里每一项都有实证，不靠推断。

## 二、先找现成的（四道筛）

| 候选 | 使用面 | 维护面 | 代价 | 结论 |
| --- | --- | --- | --- | --- |
| OTLP 直发（Langfuse 官方推荐的 Java 路径） | — | — | 零新依赖，复用现有 `OtlpHttpSpanExporter` | **采用** |
| `langfuse/langfuse-java` | 74★（< 500，按仓库规则只能当参考） | 2026-11-27 有推送 | 引入**第二条上报通道**（与 OTel 并行），样本太少 | 不引依赖 |
| spring-ai-alibaba `ChatModelObservationConvention` | 官方项目 | 活跃 | 只覆盖 ChatModel 一层，工具/RAG 那层仍要 handler；且要引 alibaba 栈 | **只借属性名与写法**，不引依赖 |
| 自建父 span 挂 userId/sessionId（Langfuse 文档示例写法） | — | — | 会撞上坑①（自建父 span 没 input/output → trace 空） | 不用；改为写在**已有**的根 span 上 |

Langfuse 本体：37,955★，最新 release **v4.88.0 / 2026-11-26**。

## 三、方案

### 3.1 两个出口并存，不是替换

`SdkTracerProvider` 加**第二个** `BatchSpanProcessor`。OTel provider 原生支持多 processor，两条出口各有
独立队列，一条挂了不拖累另一条。Jaeger 保留——验收文档 L 段全部按 Jaeger 写，换掉等于作废。

新增配置 4 项：

```yaml
claw4j:
  observability:
    langfuse:
      enabled: false
      endpoint: http://localhost:3000   # base；自动拼 /api/public/otel/v1/traces
      public-key: pk-lf-...
      secret-key: sk-lf-...
```

- **路径不能复用 `tracesEndpoint()`**：那个拼的是 `/v1/traces`（Jaeger 的），Langfuse 是
  `/api/public/otel/v1/traces`。已经写全的照原样，不重复拼。
- 认证：两个 key 都在 → `Authorization: Basic base64(pk:sk)`；**缺一个就不建这条出口并点名 WARN**
  （真 Langfuse 会 401，静默不导是最难查的那种失败）。
- 恒加 `x-langfuse-ingestion-version: 4`：不加的话 v4 数据模型最多延迟 10 分钟才可见。

### 3.2 属性映射（在既有 `LlmContentObservationHandler` 里加）

| 落点 | 属性 | 取值 |
| --- | --- | --- |
| ChatModel span | `langfuse.observation.type` | `generation` |
| ChatModel span | `langfuse.observation.input` / `.output` | 提示词全文（沿用现有截断）／回复正文 |
| ChatModel span | 模型名与 token | 已有 `gen_ai.request.model` / `gen_ai.usage.*`，实测被直接认，**不重复写** |
| Tool span | `langfuse.observation.type` | `tool` |
| Tool span | `langfuse.observation.input` / `.output` | 入参 JSON ／ 返回内容（含 `Error:` 文本） |
| RAG retrieve span | `langfuse.observation.type` | `retriever` |
| **根 span** | `langfuse.observation.input` / `.output` | 用户原话 ／ 最终答案 —— **坑①的解法** |
| 根 span | `langfuse.session.id` / `langfuse.user.id` | conversationId ／ principal 假名 |

**坑①具体怎么解**：真正的根是 Boot 的 `http post /api/chat`，不是 `spring_ai chat_client`。在 ChatClient 的
`onStart` 里读 `tracer.currentSpan()` 拿到的是**父**（＝http 那条）——这个时序我们已经踩过并写在
`LlmContentObservationHandler` 的注释里，这里正面利用它：把父 span 存进 observation context，`onStop` 时
把 query 与最终答案写回那条根。父 span 一定晚于子 span 结束，写入安全。

- 兜底：父 span 为空（没有 http 层，例如纯 CLI/异步路径）时，input/output 仍写一份在 `chat_client` 自己身上。
- `langfuse.trace.input/output` **不用**：v4 已废弃，v4 只看根 observation。

### 3.3 只写 `langfuse.*`，不写 `gen_ai.prompt` / `gen_ai.completion`

那两个是旧 gen_ai 约定，Langfuse 只是兜底认；`claw4j.prompt` 已经存在，再写一份等于同一段内容在 span 上三份。

## 四、裁决来源

**no ADR needed**（2026-11-29 评估结论）——这张票只新增一条**可选、默认关**的导出通道与一组属性映射：

- 零新依赖（复用 `OtlpHttpSpanExporter`）；
- 不改模块边界、不改公开契约、不动已有出口（Jaeger 那条一行没改）；
- 可逆：关掉开关即等于没有这条出口，删掉一个 `@Bean` 也回不来别的东西；
- 真正的裁决（用哪个观测平台）是部署决定，不是代码契约——换后端只改配置。

结论写在这里而不是 `docs/adr/`：票面本身就是这次的裁决记录，ADR 留给不可逆或跨模块的取舍。

**2026-11-29 对齐结论（人拍）**：① 先只验 `langfuse-lite`；② Jaeger 与 Langfuse 并存，**配了哪个用哪个**；
③ ADR 由我评估——评估为不需要，理由如上。

## 五、TDD 用例清单

**放哪**：`claw4j-agent/ObservabilityTest` 已 24 个 `@Test`（上限 26）→ 只加 2 条；
`claw4j-app/TraceExportTest` 4 条 → 加 3 条。**不新增测试文件**（`claw4j-app` 已 14 个，到上限）。

| 判什么行为 | 用例名 | 结果 |
| --- | --- | --- |
| 关着时一个 `langfuse.*` 都不加；开着时 ChatModel span 有 `type=generation` 与 input/output，Tool span 有 `type=tool` 与入参/返回 | `ObservabilityTest#langfuseAttributesOnlyWhenEnabled` | ✅ |
| 用户原话与最终答案落在**根** span 上，session/user 也在根上（坑①） | `ObservabilityTest#queryAndAnswerLandOnRootSpan` | ✅ |
| 端点拼成 `/api/public/otel/v1/traces`，写全的不重复拼 | `TraceExportTest#langfuseTracesPathIsNotDoubled` | ✅ |
| 两个 key 都在才带 Basic 头；缺一个不建出口 | `TraceExportTest#basicAuthOnlyWhenBothKeysPresent` | ✅ |
| 两个出口并存：同一条 span 两边都收到 | `TraceExportTest#bothSinksReceiveTheSameSpan` | ✅ |

复核：2026-11-29 `./mvnw -o clean verify` 全绿（agent 250 / app 150 / eval 21，构建 11 个模块全 SUCCESS）。

## 九、落地记录（2026-11-29）

**实测（langfuse-lite 0.1.1 / 内核 4.83.0，双出口同时开着）**：

- 树：`trace · user lf3 · session claw4j:user:lf3:http:http:lf3 · 18 observations · 22502 tokens`，
  第 4 层起是那串 advisor，模型层 `GENERATION chat deepseek-flash 8874→293 tok`，工具有 `TOOL execute_tool …`。
- 根 span：`input=用一句话说明你能做什么`、`output=` 那一整段回答——**trace 级输入输出通了**（坑①绕开）。
- generation：`input` 3289–3310 字符（完整提示词，`[SYSTEM] # 你是谁…` 开头）、`output` 是回答。
- tool：`execute_tool demo_now` 的 `input={"unit":"ms"}`、`output=子进程 16753 在 1795908560.022 报时`。
- Jaeger 同执行（`claw4j.execution.id=355e9888…`）仍有 **25 个 span**——第二条出口没影响第一条。

**第一版漏了一处，端到端才发现**：工具的 `langfuse.observation.input` 根本没写。单元测试只断言了
generation 与根，工具那层没断言，而 Langfuse 树里的 `TOOL` 类型又是它自己从 `gen_ai.operation.name`
推出来的——看起来「都对」，其实入参一格是空的。补了两处：handler 里显式写 `type=tool` + 入参；
`chatUnderRoot` 里加一次工具观察，把这一行断言上。
**教训**：映射表里每一行都得有一个断言跟着，否则「e2e 看着正常」会替它兜底——兜不住的时候没人知道。

**顺带改名**：`OtlpConfiguredCondition` → `SinkConfiguredCondition`。原判据只看通用端点，只配 Langfuse
的部署会因此不建 provider（一条也收不到，配置看着还对）。判据改成绑定一次配置问
`exportingAny()`，不在这里重写「什么算配好」。

**测试计数**：`ObservabilityTest` 24 → 26（到上限）、`TraceExportTest` 4 → 7，未新增测试文件。

## 六、缺口（不勾进验收）

- **只验到 langfuse-lite**：无鉴权、无 prompt 管理/评估/看板/指标 API；真 Langfuse 自托管要 7 个容器、
  约 980MB 镜像，官方建议 4 核 / 16GiB（本机 Docker 给了 7.7GiB）。生产形态另开票。
- **成本不接**：`langfuse.observation.cost_details` 不写，成本由 Langfuse 侧按模型单价算。
- **session/user 不逐 span 传播**：v1 只落根 span。observation 级按 session 过滤需要 OTel Baggage，
  属另一件事（文档提示 Baggage 会跨服务边界传播，敏感信息不能放）。
- **prompt 管理 / 数据集 / 评估**：不接。

## 七、Demo（验收判据）

1. `langfuse-lite observations` 能看到一轮问答，trace 上有 input（用户原话）与 output（答案）。
2. `langfuse-lite tree <trace>` 里第一个模型 observation 是 `GENERATION`，带模型名与 `120→45 tok` 这类 token 数。
3. 一次工具调用在树里是 `TOOL` 类型，input 是入参。
4. Jaeger 里同一轮 trace 仍在、属性没少（两个出口并存）。

## 八、环境备注（供复跑）

- `langfuse-lite`：`npx -y langfuse-lite serve`，监听 `:3000`，数据 `./.langfuse/lite.db`，
  健康检查 `GET /api/public/health`，CLI 子命令 `observations` / `tree` / `sql`。
- **踩坑记录**：探测镜像可用性时用了 `timeout 25 docker manifest inspect …`，而 macOS 没有 `timeout`
  命令 → 全部返回非 0，被读成「所有镜像源都没有 langfuse」。**这是假阴性**，去掉 `timeout` 后
  `docker.1ms.run` 与直连 Docker Hub 都能拉到。以后探测命令先确认命令本身存在。
