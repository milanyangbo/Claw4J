# 18 流式那一轮也判忠实度：换 `.stream().chatClientResponse()`

**Status:** resolved

## 为什么

票 16 留下的缺口，写在它自己的「缺口」一节：`streamInLane` 用 `.stream().content()`
拿到的是 `Flux<String>`，检索原文在这一步就没了，所以流式只能判相关性、判不了忠实度。
用户裁决（2026-11-30）：同意为此改流式主路径。

## 裁决

**无需 ADR**：对外行为（出站分块文本、TTFT 口径、空答案计数、审计）一条都不变，
只是把内部元素类型从 `String` 换成 `ChatClientResponse`；删掉即回退。

## 事实（`spring-ai-client-chat:2.0.2` / `spring-ai-rag:2.0.2` 源码 + 官方文档核对）

- **原文丢在哪一步**：`DefaultChatClient.DefaultStreamResponseSpec#content()` 的实现是
  `chatResponse().map(取文本).filter(StringUtils::hasLength)`。而 `RetrievalAugmentationAdvisor.after()`
  把 `DOCUMENT_CONTEXT` 写进 `ChatResponse.metadata`，`after()` 又只在
  `AdvisorUtils.onFinishReason()` 为真时被调（`BaseAdvisor#adviseStream`）——那一帧只带
  finishReason、文本为空，**正好被上面那个 filter 扔掉**。
- **更稳的读法在 `context()` 里**：`ChatModelStreamAdvisor#adviseStream` 给**每一帧**都建
  `ChatClientResponse.builder().context(Map.copyOf(chatClientRequest.context()))`，而
  `DOCUMENT_CONTEXT` 是 `RetrievalAugmentationAdvisor.before()` 放进 context 的 →
  **第一帧的 `ChatClientResponse.context()` 里就有 `rag_document_context`**，不依赖 finishReason。
  断流、上游不给 finishReason 时照样拿得到。
- **官方口径就是这个**：文档「stream() return values」写明
  `Flux<ChatClientResponse> chatClientResponse()` "giving you access to additional data used
  during the execution of advisors (e.g. the relevant documents retrieved in a RAG flow)"；
  issue #1747 维护者的答复也是让读 `ChatClientResponse.context()`，不是读 metadata。
- **同一份 `StreamResponseSpec` 只能订阅一次**：advisor 链是有状态的栈
  （`DefaultAroundAdvisorChain#nextStream` 里 `streamAdvisors.pop()`），`content()` 与
  `chatClientResponse()` 各订阅一次，第二次必报 `No StreamAdvisors available to execute`
  ——#1747 里就是这个报错。所以只能订阅一次，从同一帧里同时取文本与 context。
- **官方评估 API 只接完整字符串**：`EvaluationRequest(userText, dataList, responseContent)`，
  没有流式变体，`Testing` 文档的示例也是 `.call()` 之后取 metadata。→ 聚合后判，与现在的做法一致，
  不需要为「流式评估」另找框架能力。

## 做什么

1. `ChatClientAgentPort#streamInLane` 改成**单次订阅** `.chatClientResponse()`，
   每帧自己取文本：`chatResponse → getResult → getOutput → getText`，任一层为 null 当空串。
2. **补回 `content()` 送的那层过滤**：空文本帧不发 `onChunk`（只有 retrieve 过原文的末帧是空的，
   但首帧常常也只有 role）。不补的话每轮多发一条空消息。
3. **TTFT 只在「第一帧有文字」打点**（保持现在的口径）：`firstChunkAt.compareAndSet` 挪到
   取到非空文本之后，否则首帧空 content 会报出一个假的 1ms。
4. 用 `AtomicReference<ChatClientResponse>` 记住第一帧，收尾时
   `documentsOfContext(ref.get())` 取出 `List<Document>` 传给 `evaluateQuality`。
5. `documentsOf` 旁边加一个从 `ChatClientResponse#context()` 取的入口，非流式仍走
   `ChatResponse#getMetadata()`（那条路 `after()` 一定跑过）。

## TDD 用例清单

| 判什么行为 | 用例名 | 先红的样子 | 结果 |
| --- | --- | --- | --- |
| 流式这一轮把检索原文交给评估（末帧带 finishReason 的正常流） | `ObservabilityTest#streamingTurnHandsRetrievedDocumentsToEvaluation` | ❌ 现在 `evaluateQuality(..., List.of())`，忠实度一次都不跑 | ✅ |
| 上游断了、没有 finishReason 帧时也拿得到（同一条用例的第二个场景） | `ObservabilityTest#streamingTurnHandsRetrievedDocumentsToEvaluation` | ❌ 改读 `ChatResponse.metadata` 时红 | ✅ |
| 首帧没有文本时不计 TTFT | — | ❌ 现在按帧打点 | ⏳ 钉不住，见缺口 |
| 只带 finishReason 的末帧不当作正文发出去 | — | ❌ 换完不补过滤时多一条空 chunk | ⏳ 钉不住，见缺口 |

用例并进 `ObservabilityTest`（不新开文件：`claw4j-agent` 测试文件数卡在上限）：两种流写成**一条**用例的
两个场景，因为「有 finishReason」与「断流」验的是同一件事——原文到底从哪个字段来。
一开始这两条放在 `ChatPipelineTest`，把那个文件顶到 28 个方法（上限 26），于是按「拆功能不拆文件」
搬到了 `ObservabilityTest`（21 → 22）。后两条辅助用例写了、跑了、也验了反例，发现**改坏了不红**，见「缺口」。

复核：2026-11-30 `./mvnw -o -pl claw4j-agent -am test -Dtest=ObservabilityTest,ChatPipelineTest`
（先 `source .env`）全绿：48 run / 0 failure / 0 error。

反例验过一条，而且是本票最想钉的那条：把 `documentsOfContext(response)` 换回
`documentsOf(response.chatResponse())`（即改读 metadata），**两条都红**。
顺带实测出一个比源码推理更硬的事实：这条链上 `ChatResponse.metadata` 里**根本没有**
`rag_document_context`——打印出来只有 `id / usage / rateLimit`，因为 `after()` 写进去之后
又被 `ChatClientMessageAggregator` 重建 ChatResponse 时丢掉了。所以「读 context」不是风格选择，
是唯一能拿到原文的那条路。

## 缺口

- **判分用的答案文本是我们自己拼的**：与发出去的分块一致（`StringBuilder` 累加），
  但如果调用方在客户端截断，评估仍按完整答案判——这是既有行为，不在本票改。
- **采样率与判分成本翻倍**：流式这一路从 1 次判分调用变 2 次（相关 + 忠实），
  只对采样命中的轮次生效。`FactCheckingEvaluator` 在 2.0.2 把整段回答当一个 claim，所以是 +1 不是 +N。
- **两条"防回归"用例钉不住（2026-11-30 实测）**：
  - `finishReasonOnlyFrameIsNotForwarded`：去掉空帧守卫，出站文本仍是 `["第一块", ""]`——
    空帧走到发送那一步时 `stripper.feed("")` 出来还是空串，压根不会多一条消息。
  - `firstFrameWithoutTextDoesNotMarkTtft`：把 TTFT 打点提到空帧判断之前，实测 TTFT 仍是
    0.16s——说明空文本帧**到不了**这一层（被 `ToolCallingAdvisor` 那层处理掉了），
    首帧空 content 的场景在这条链上不成立。
  两条都是"改坏了也不红"的假覆盖，删掉；守卫本身留着，注释写成防御性，理由写在这里。
- **`no_context` 仍未计数**：断流+无检索两件事叠在一起时只能靠「忠实度没出现」推断。
  要不要加 `claw4j.quality.skipped{reason=no_context}` 另说，不在本票。
