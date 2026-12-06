# 03 会话里该看到自己的话，不是知识库外壳

**Status:** in progress

**裁决来源：** 无需 ADR：读写各改一处，不新增存储、不改框架行为。

## 问题

页面上每条用户历史都是

```
下面是从内部知识库里检索到的资料，可能相关、也可能不相关。
---------------------
（这一轮没有检索到任何资料。）
---------------------
用法：…
问题：{真正那句话}
回答：
```

侧边栏标题也被截成"下面是从内部知识库里…"。看着像历史被改写了，实际是**每一轮落库的就是这条**：
知识库那层在记忆那层外层（`ORDER = DEFAULT_CHAT_MEMORY_PRECEDENCE_ORDER + 10`，
`SESSION_MEMORY = HIGHEST_PRECEDENCE + 1000`），改写先发生，`SessionMemoryAdvisor.before()`
原样把改写过的那条写进 `ai_session_event`。

库里这条和你亲口说的没有区别：`payload` 里只有合成文本，`metadata` 是 `{}`，`synthetic` 是 `false`。
所以显示层拿不到原话——**要显示自己的话，就得在写的时候把原话一起留下**。

## 为什么不靠显示层猜

`claw4j.rag.answer.instructions` 能整段替换，读侧拿不到"这一轮用的是哪一版模板"；
按"问题：…回答："去切，正文里本来出现这两个词时就会切掉用户话的前半段。
猜错的方向是**少显示内容**，且不报错——正是"看起来在正常工作"的坏。

## 做什么

1. **写入侧留一份原话**：`PromptComposer` 构造 user 消息时带 message metadata
   （键 `claw4j.userText`，值是**已脱敏**的那句）。这条链每一环都已核过：
   `ChatClient.PromptUserSpec.metadata` → `Prompt#augmentUserMessage` 用
   `userMessage.mutate().text(...)`（`mutate()` 拷 parts 与 metadata，RAG 只换 text）
   → `SessionMemoryAdvisor.before()` 原样落库 → `SessionEventCodec` 把
   `message.getMetadata()` 写进 payload 的 message body，读回时还原。
2. **读侧优先取它**：`JdbcSessionQuery` 的 `turnOf` 与 `firstUserText` 先看 metadata，
   有就用它（正文与侧边栏标题同源，一处判）。
3. **旧数据兜底**：没有 metadata 的那批（本票之前落的），按知识库外壳切一次——
   开头是 `下面是从内部知识库里检索到的资料`、结尾是 `回答：`，从尾部往前找 `问题：`，
   中间那段就是原话。三个条件缺一个就**原样返回**（宁可露出外壳，也不切掉用户的话）。
4. 不改 `message_content`：框架靠"库里最后 k 条 = 本次请求的前 k 条"认前缀，改一字都不行。

## 验收

| 判什么行为 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| metadata 里有原话时，正文用它 | `SessionMetadataTest#turnPrefersRecordedUserText` | 返回合成文本 | ✅ |
| 旧数据按外壳切出原话 | `SessionMetadataTest#legacyShellIsUnwrapped` | 返回整段外壳 | ✅ |
| 不是外壳（用户自己就写「问题：」）时原样返回 | `SessionMetadataTest#plainTextIsLeftAlone` | 被切掉前半段 | ✅ |

用例并进 `SessionMetadataTest`：`claw4j-agent` 的测试文件数已到 30（上限），主题也相邻——
都是"会话读侧的口径"。

真机：新跑一轮，`/api/sessions/{id}/messages` 的 user 行是原话；`ai_session_event.message_content`
仍是合成文本（前缀一致性没变）；旧会话 `web-20261206-5x08qg` 同接口也是原话。

## 复核

2026-12-06 22:5x 落地。三条用例绿（`SessionMetadataTest` 6 条全绿），`claw4j-agent` 整模块带 `.env` 全绿。

真机（`claw4j_demo` 库，新包 22:48）：

- 新跑一轮 `web-20261206-ownwords2` 发「再说一个字：行」：`payload` 里 `"userText":"再说一个字：行"`，
  `message_content` 仍是「下面是从内部知识库里检索到的资料…」；`/api/sessions/{id}/messages` 的 user 行
  是「再说一个字：行」；侧边栏标题也是它。
- 旧会话 `web-20261206-5x08qg`（8 轮全是外壳）：接口与标题都已是原话（「你是谁？」「怎么不回话了」），
  走的是兜底剥离，没有动一行历史数据。
- 页面截图：左栏与气泡都不再有外壳。

**顺带查出来的一件事，与本票无关**：新建会话的**第一条**消息不落库（会话行建了、模型答了、
`ai_session_event` 零条；发第二条就正常）。对照实验做过了：把 `PromptComposer` 的改动退回去重新打包，
同样丢首条——不是本票引入的。PG 日志里没有外键/唯一约束错误，应用日志也没有 WARN，
说明 `appendEvent` 那一句根本没被调到。另开一票查。

## 不做

- 不回写历史 `message_content`——那是给模型的，改了等于改历史前缀。
- 不为了显示多存一份**未脱敏**原文：脱敏是安全设计，页面看到的就是"脱敏后的我那句"。
- 不在前端剥离：前端不该知道知识库外壳长什么样。
