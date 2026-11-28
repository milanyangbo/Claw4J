# 07: 链路追踪补齐：工具入参/返回、MCP 传输、RAG 检索、会话历史

**What to build:** 把"过程"补进 trace。现在 span 树只到"哪一步走了多久"，看不到
"工具收到了什么参数、返回了什么"、"这次 MCP 调用发给哪个 server、走了哪种传输"、
"检索召回了哪几段、分数多少"、"这一轮带了几条历史"。

现状（2026-11-28 实测，开观测 + 开 RAG 的一轮工具调用，24 个 span）：

| 想看什么 | 现在有没有 | 证据 |
| --- | --- | --- |
| 工具被调了几次、各多久 | **有** | `execute_tool query-sales`、`execute_tool tool-search-tool`，带 `spring.ai.tool.call.id` / `definition.name` / `definition.schema` |
| 工具收到什么参数、返回什么 | **没有** | `ToolCallingObservationContext.getToolCallArguments()/getToolCallResult()` 框架都已备好，没人读 |
| MCP 走了哪个 server、哪种传输 | **没有** | MCP 工具混在普通工具里，`execute_tool` 分不出来 |
| MCP 连不上/重连 | **没有 span**（只有日志 WARN） | `McpToolProvider.contact/retry` |
| RAG 召回几段、分数多少、重排多久 | **没有** | 只有外层 `retrieval_augmentation` 一个 advisor span；耗时只能拿它与 `disclosure_tool_calling` 的起始差倒推（≈1.1 秒） |
| 这一轮带了几条历史 | **没有** | `session_memory` 是空壳 span，只有 advisor.name/order |
| 完整提示词 | 有，但**截断会切掉当前提问** | `claw4j.prompt` 只留前 4000；实测 4017 字符时 grep 不到本轮提问 |

**为什么重要：** 之前几轮排查（工具没被检索、Bash 不在清单、模型自己念叨没工具）方向一再跑偏，
根子就是"只有耗时、没有内容"。工具入参与返回是最贵的那条证据：模型说"我查了"、
工具返回空、模型编一个数字，这三种情况在 trace 里必须能分开。

**Status:** resolved

**Demo:** 一轮"华东区成交额"问答，Jaeger 里能看到
`execute_tool query-sales` 上挂着入参与返回摘要；如果是 MCP 工具，另有一条 `mcp <server>` 子 span
与其 server/传输属性；RAG 问答里有一条 `claw4j.rag.retrieve`，带命中段数与分数；
`session_memory` 上有历史条数；`claw4j.prompt` 超长时保留头与尾、中间标注省略了多少。

- [x] 工具：`execute_tool` span 挂 `claw4j.tool.arguments` / `claw4j.tool.result`（截断，与 prompt 同一套规则）
- [x] MCP：`McpToolCallback` 里起 `mcp <server>` span，挂 `claw4j.mcp.server` / `.tool` / `.outcome` / `.result_chars`；握手另起 `mcp connect <server>`
- [x] RAG：检索入口起 `claw4j.rag.retrieve`，挂 `candidates` / `injected` / `top_score` / `injected_chars` / `top_k` / `rerank`
- [x] 会话：挂在 `chat <模型>` 上——`claw4j.prompt.messages` / `.history_messages` / `.chars`（`session_memory` 那个 span 上取不到消息，只能从提示词数）
- [x] 截断：`claw4j.prompt` 改成头 + 尾，中间写"省略 N 字符"
- [x] 验收文档 L 段按实测更新，补 L9（工具与 MCP）

## 落地记录（2026-11-29）

- 属性原先全挂在**父** span 上：`DefaultTracingObservationHandler` 在 `onStart` 建 span、
  到 `onScopeOpened` 才设成当前。内容 handler 改到 `onScopeOpened` 取 span 才对上。
- **启动期 MCP 握手一开始没有 span**：handler 装在 `SmartInitializingSingleton`（全部单例建完之后），
  而握手发生在 `McpToolProvider` 的构造函数里。改成 `BeanPostProcessor`，注册表一被创建就装上。
- 那里还踩了一个坑：用 `registry.isNoop()` 判空。注册表刚建出来时 Micrometer 会算成 noop
  （实测 `isNoop()=true`，因为这时既没 handler 也没 `MeterRegistry`），于是整段跳过且不报错。
  判据改成「不是 `ObservationRegistry.NOOP` 那个单例」。
- 实测：12 个 server 各一条 `mcp connect`（phase=startup、outcome=up、tools 数、46–203ms）。
