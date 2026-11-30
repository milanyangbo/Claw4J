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

- **流式为什么读不到**：`content()` 的实现是
  `chatResponse().map(取文本).filter(StringUtils::hasLength)`，带 finishReason、正文为空的收尾帧
  被它滤掉；而原文是 `RetrievalAugmentationAdvisor.after()` 写进 `ChatResponse.metadata` 的，
  `after()` 又只在 `AdvisorUtils.onFinishReason()` 为真时被调（`BaseAdvisor#adviseStream`）——
  就写在被滤掉的那一帧上。**断流时那一帧根本不来，metadata 里也就永远没有原文。**
- **同一个 metadata，两条路的可靠性不同**：非流式一定跑到 `after()`（`ChatModelCallAdvisor`），
  所以读 metadata 就够；流式只有正常收尾才有那一帧，所以只能读 `context()`。
  这不是风格选择，是「断流也要能判」这条需求决定的。
- **一处曾经的误判（记下来免得再犯）**：我一度以为流式的 metadata 是被
  `ChatClientMessageAggregator` 重建响应时丢掉的，依据是打印出来只剩 `id / usage / rateLimit`。
  2026-11-30 复评时用变异验了一遍——把读法换成 metadata，**带 finishReason 的场景照样通过**，
  只有断流那条红。原因是 `ChatResponseMetadata#toString()` 不打印自定义键，我读错了证据。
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
4. 用一个 `AtomicReference<List<Document>>` 攒下原文（初值空列表）：每帧看一眼，为空才去
   `documentsFromContext(response)` 取——**第一个非空帧胜出**，之后不再覆盖；收尾时整个传给
   `evaluateQuality`。存列表而不是存响应：真要的还是那几条文档，多留一个框架对象只会让
   「谁负责释放」变模糊。
5. `documentsOf`（非流式，读 metadata）与 `documentsOfContext`（流式，读 context）共用
   `documentsOfValue(Object)` 做「是不是 `List<Document>`」这一步判断。

## TDD 用例清单

| 判什么行为 | 用例名 | 先红的样子 | 结果 |
| --- | --- | --- | --- |
| 流式这一轮把检索原文交给评估（末帧带 finishReason 的正常流） | `ObservabilityTest#streamingTurnHandsRetrievedDocumentsToEvaluation` | ❌ 现在 `evaluateQuality(..., List.of())`，忠实度一次都不跑 | ✅ |
| 上游断了、没有 finishReason 帧时也拿得到（同一条用例的第二个场景） | `ObservabilityTest#streamingTurnHandsRetrievedDocumentsToEvaluation` | ❌ 改读 `ChatResponse.metadata` 时红 | ✅ |
| 非流式也从 metadata 把原文交给评估（同一条读法的守门人） | `ObservabilityTest#nonStreamingTurnHandsRetrievedDocumentsToEvaluation` | ❌ 把 `documentsOf` 改成恒返回空即红 | ✅ |

原本还有两条「防回归」用例（首帧空文本不计 TTFT、只带 finishReason 的末帧不当正文发），
跑了反例发现**改坏了也不红**，删掉了——理由与实测过程在「缺口」里。

用例并进 `ObservabilityTest`（不新开文件：`claw4j-agent` 测试文件数卡在上限）：两种流写成**一条**用例的
两个场景，因为「有 finishReason」与「断流」验的是同一件事——原文到底从哪个字段来。
一开始这两条放在 `ChatPipelineTest`，把那个文件顶到 28 个方法（上限 26），于是按「拆功能不拆文件」
搬到了 `ObservabilityTest`（该文件 22 → 23 个用例）。后两条辅助用例写了、跑了、也验了反例，发现**改坏了不红**，见「缺口」。

复核：2026-11-30 `./mvnw -o -pl claw4j-agent -am test -Dtest=ObservabilityTest,ChatPipelineTest`
（先 `source .env`）全绿：49 run / 0 failure / 0 error；`./scripts/verify.sh` 也全绿
（失败 0 / 错误 0 / 跳过 0，agent 20 文件 / 26 方法 / 67.5%）。

反例验过一条，而且是本票最想钉的那条：把 `documentsOfContext(response)` 换回
`documentsOf(response.chatResponse())`（即改读 metadata），**断流那个场景红**——带 finishReason
的场景照样绿，因为那一帧的 metadata 里确实有原文（这条差别第一次评审判错了，见「事实」最后一条）。

**2026-11-30 代码评审后补的**：评审指出「票面事实自相矛盾、且非流式原文传递零覆盖」——
矛盾是真的（上面已拆成「流式丢两层 / 非流式留得住」两条），覆盖也是真的缺。补了
`nonStreamingTurnHandsRetrievedDocumentsToEvaluation`，并把断流那个场景从 `hasSize(1)`
改成比对正文（只数条数证明不了是那条原文）。反例：把 `documentsOf` 改成恒返回空列表，新用例红。
同轮按评审清掉四处注释问题（变更史、过期 `@param`、Javadoc 里的 Markdown 加粗）。

**第三次复评（同一天）**：指出测试文件里还留着上一轮被推翻的结论（生产注释改了、测试注释没改），
以及「断流也不丢」这个 `@DisplayName` 名不副实——那条流是正常完成、只是没有 finishReason 帧，
真断流（异常终止）根本走不到评估。注释与名字都改准了，后半条记进「缺口」。

**第二次复评（同一天）**：上一轮我在「事实」里写下「metadata 被聚合器丢掉」，这次被要求就地验证——
变异后只有断流那条红，说明带 finishReason 的帧 metadata 里**有**原文，我当初是被
`ChatResponseMetadata#toString()` 不打印自定义键骗了。票面与代码注释都已改正，误判本身也记在
「事实」最后一条，免得下次再有人顺着那个错结论去改。

## 缺口

- **判分用的答案文本与用户看到的不是同一串**：评估用 `answer`（`StringBuilder` 原样累加），
  出站发的是过完 `OutboundText.StreamStripper` 的版本。两者差异只在 markdown 标记上，
  但如果评估结果与用户感受不一致，先看这里的差别。
- **采样率与判分成本翻倍**：流式这一路从 1 次判分调用变 2 次（相关 + 忠实），
  只对采样命中的轮次生效。`FactCheckingEvaluator` 在 2.0.2 把整段回答当一个 claim，所以是 +1 不是 +N。
- **两条"防回归"用例钉不住（2026-11-30 实测）**：
  - `finishReasonOnlyFrameIsNotForwarded`：去掉空帧守卫，出站文本仍是 `["第一块", ""]`——
    空帧走到发送那一步时 `stripper.feed("")` 出来还是空串，压根不会多一条消息。
  - `firstFrameWithoutTextDoesNotMarkTtft`：把 TTFT 打点提到空帧判断之前，实测 TTFT 仍是
    0.16s——说明空文本帧**到不了**这一层（被 `ToolCallingAdvisor` 那层处理掉了），
    首帧空 content 的场景在这条链上不成立。
  两条都是"改坏了也不红"的假覆盖，删掉；守卫本身留着，注释写成防御性，理由写在这里。
- **真·断流不评估**：`evaluateQuality` 在 try 里、`blockLast()` 之后，异常终止的流走 catch 直接
  重新抛出，评估一次都不跑。用例里那个「没有 finishReason 帧」的场景是**正常完成**的流，
  不是异常终止——两者在票里被混着叫过「断流」，措辞已改准。要不要给半截答案判忠实度是产品问题
  （半截答案本身就不完整，判出来的低分未必是模型的问题），本票不做。
- **`no_context` 仍未计数**：断流+无检索两件事叠在一起时只能靠「忠实度没出现」推断。
  要不要加 `claw4j.quality.skipped{reason=no_context}` 另说，不在本票。
