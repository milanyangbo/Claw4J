# 37 流式入口也要换掉「撞上限」那句话

**Status:** resolved

**Depends on:** 33（`cappedText` 三条判定，那一条只覆盖非流式入口）；ADR-0027 决定五

## 为什么

2026-12-04 演示实跑（recon15）里，模型读满 8 次 `Read` 触发单工具上限。用户拿到的最终回答是：

```
Tool call limit (8) exceeded for tool 'Read'. No further calls to this tool are allowed in this turn.
```

这句话同时进了 SSE 的三条 `text.delta` 和会话表（`claw4j_session.ai_session_event` seq 141），
也就是说它既被展示、也被落库。

## 事实

- `cappedText`（`ChatClientAgentPort:979`）确实把框架原文换成 `TOOL_CALL_CAPPED`，票 33 有两条用例钉着。
- 但它只在**非流式**入口被调用：`ChatClientAgentPort:608`。
- **流式**入口（`:840`）拿到每一帧就直接 `answer.append(chunk)` 并 `onChunk.accept(...)`，
  没有任何超限判定。所以超限那句在这里只是一帧普通正文。
- 三条非流式用例（`ChatPipelineTest#theToolCallCapAnswersWithOurOwnWords` 等）走的是 `reply`，
  覆盖不到这条路径——这就是"改了却仍然外泄"的原因。

## 方案

在流式帧入口加一处判定，命中就换成我们的话，并且不再转发后续帧：

| 形态 | 现在 | 改后 |
| --- | --- | --- |
| 帧文本含 `tool call limit (`（小写后比） | 原样转发 + 落进 `answer` | 换成 `TOOL_CALL_CAPPED`，转发一次，之后不再转发 |
| 正常回答里恰好出现这几个词 | 原样转发 | 同样被换掉（已知误伤，措辞改为"这一轮工具调用次数到顶了"之后概率极低） |
| 结束信号 | 正常发 | 照旧（`onChunk` 的 final 那一块不动） |

复用 `CAPPED_MESSAGE_MARK`，不新增判据。

**已知限制**：如果框架把这句话拆成多帧，第一帧会先漏出去。本版实测是一帧
（recon15 的三条 `text.delta` 里第一条就是完整那句），所以按帧判够用；真遇上拆帧，
再把判定改成"攒够 N 个字符前先不发"。

## TDD 用例清单

| 判什么行为 | 用例名 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 流式里撞上限那句被换成我们的话，且不外泄原文 | `StreamingCappedAnswerTest#cappedSentenceIsReplacedInTheStream` | 现状转发英文原文，断言"不含 tool call limit"红 | ✅ |
| 正常流式回答不受影响（回归） | `StreamingCappedAnswerTest#ordinaryStreamIsUntouched` | 误伤判定写宽了会红 | ✅ |

用例放新文件：`claw4j-agent` 测试文件 26 个（上限 30），`ChatPipelineTest` 已顶到 26 条方法，
不能再往那个文件塞——这也正是"流式没被测到"的一半原因。

复核：2026-12-04

- `./mvnw -o -pl claw4j-agent -am -Dtest=StreamingCappedAnswerTest,ChatPipelineTest test`
  —— 28 用例全过。先红时正是 `cappedSentenceIsReplacedInTheStream`（转发的是英文原文）。
- `./scripts/verify.sh` 结果记在收票当次：失败/错误/跳过 0。
- 实现：`ChatClientAgentPort` 流式 `doOnNext` 里加 `AtomicBoolean capped` + `isCappedSentence`，
  命中就换成 `TOOL_CALL_CAPPED` 并停发后续帧；判据复用 `CAPPED_MESSAGE_MARK`，与非流式同一份。

## 不做

- 不动 `MAX_CALLS_PER_TOOL` 的默认值，也不改判定链。每工具上限**本来就可配**
  （`claw4j.agent.tool-call-limit-per-tool`，`application.yml:103` 默认 8）——
  演示里撞上限是我没给部署设这个值，不是缺配置项。
- 不改 `onLimitExceeded(THROW)`：换成 `RETURN_ERROR_RESPONSE` 会让模型再试一次，上限等于没设
  （`ToolCallBudget` 的类注释已记这条取舍）。
