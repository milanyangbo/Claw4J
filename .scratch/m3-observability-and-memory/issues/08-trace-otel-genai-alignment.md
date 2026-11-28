# 08: 追踪对齐 OTel GenAI 约定：错误、成本、TTFT、资源属性

**What to build:** 把 2026-11-29 对着 OTel GenAI 语义约定盘出来的缺口补上。原则不变：
**不新增埋点层**，能在既有 span 上加属性/指标的就地加。

现状与缺口（全部有实测或代码依据）：

| # | 缺口 | 证据 |
| --- | --- | --- |
| 1 | 工具失败在 trace 里看不出来 | 实测：读越界路径，`execute_tool -read` 是 `otel.status_code=OK`，只有 `claw4j.tool.result` 里那串 `Error: Access denied…` 能看出失败 |
| 2 | 没有 `gen_ai.client.token.usage` | `/actuator/metrics` 105 个指标里只有 `claw4j.model.tokens`（自家 counter），无约定名直方图 |
| 3 | 模型/工具失败没有 `error.type` | 框架只落 `otel.status_code` |
| 4 | 流式 TTFT 量不出来 | 实测流式一轮 `chat_client` 10451ms，`chat deepseek-flash` 800ms，中间 9.6s 无 span 覆盖 |
| 5 | 资源属性只有 `service.name` | 缺 `service.version` / `deployment.environment.name` |
| 6 | 内容属性恒开、无开关 | prompt / reasoning / tool args 都是业务数据，生产应可关 |
| 7 | 根 span 没有「谁在问」 | 只有 `conversation.id` 与 `execution.id` |
| 8 | `MeteredToolCallback` 里两个属性常量成了死代码 | 自建 span 删掉后无人使用 |

**Status:** resolved

**Demo:** 一次失败的工具调用在 Jaeger 里 status=ERROR、带 `error.type`；一轮流式问答有 `claw4j.stream.first_chunk_ms`；
`/actuator/metrics/gen_ai.client.token.usage` 有数；resource 上能看到 `service.version` 与 `deployment.environment.name`；
关掉 `capture-content` 后 prompt/reasoning/tool 内容都不再上 span。

- [x] 工具：`claw4j.tool.outcome` + `claw4j.error.type` + span error（异常被框架吞掉，靠 context 标记带出来）
- [x] 模型：`onError` 打 `error.type` 与 span error
- [x] `gen_ai.client.token.usage` 直方图（tag：token.type / request.model / provider）
- [x] 流式：`claw4j.stream` span + `first_chunk_ms`
- [x] 资源属性：`service.version`、`deployment.environment.name`
- [x] `claw4j.observability.capture-content`（默认 true）
- [x] 根 span：`claw4j.user`
- [x] 删死代码 / 复用常量
- [x] 验收文档 L 段同步

**不做（写清理由，别留悬念）：**
- **尾部采样**：需要 Collector，本机没有；现在只有 head 采样比例，调低会连事故 trace 一起丢，这条得等有 Collector 的部署再谈。
- **导出侧自监控（队列丢弃计数）**：`BatchSpanProcessor` 的丢弃不对外暴露，要拿得自己包一个 processor，收益小。
- **内容外置到日志/对象存储**：现在的做法是截断进属性（头 1200 + 尾 2600）。根治要换存储模型，属于另一件事。

## 落地记录（2026-11-29）

**第一版漏了一半**：只按「工具抛异常」判失败，实测那条越界读却仍是 `outcome=ok`。原因：
Spring AI 自带的工具（`Read` 等）**不抛异常**，直接把失败渲染成 `Error: …` 字符串返回
（`DefaultToolExecutionExceptionProcessor` 也是这个形状）。补了第二条通道（文本前缀 `Error:`），
值记 `ToolReportedError` 以示与抛出型区分。实测后：`status=ERROR` / `outcome=error` / `error.type=ToolReportedError`。
**教训**：能不能判失败，先看失败是怎么回来的，不要从「异常」这个词出发。

实测汇总：
- `gen_ai.client.token.usage` → COUNT=6 / TOTAL=27055 / MAX=8993（一轮三次模型调用）
- resource → `service.version=dev`、`deployment.environment.name=local`
- 流式 → `claw4j.stream` 17920ms，`first_chunk_ms=17578`（同轮 `chat <模型>` 只有 800ms）
- 成功工具仍 `outcome=ok`（回归确认）
