Status: ready-for-agent

# 工具准入独立成模块：`claw4j-toolaccess`

## Problem Statement

`claw4j-agent` 是唯一一个「什么都往里放」的模块，132 个类、23262 行。里面
`io.github.claw4j.agent.toolaccess`（13 个类、2893 行）回答的是另一个问题：

> 这一轮对话，模型能看见、能检索到哪些工具。

它与编排混在一起带来两个具体麻烦：

1. **`claw4j_tool` 这份 schema 没有主人。** 迁移 `V7__tool_index.sql` / `V8__tool_description.sql`
   建的是 `claw4j_tool`，读写它的是 `ToolVectorStore` / `ToolDescriptionTranslator`，
   两者都在 agent 的一个包里。而 agent 同时拥有 `claw4j_agent`（会话、运行、审计）与
   `claw4j_rag`（知识库向量）的迁移。三份 schema 在一个模块里，「工具向量不许挤进知识库那张表」
   这条约束只能靠代码里两处字符串碰巧不同来维系。
2. **两个互不相干的变化原因挤在一处。** toolaccess 2893 行（改动来自「模型该看到什么」，
   是安全边界），observability 3479 行（改动来自「要采什么指标」）。ADR-0010 的拆模块判据
   第三条原文就是「模块内出现两个以上互不相干的变化原因且都超过千行时拆」。

再往后一步：谁想替换工具检索（换成别的 embedding、别的新词表），现在必须连整个 agent 一起看。

## Solution

一张票：把这块整包搬成新模块 `claw4j-toolaccess`，包名去掉 `agent` 这一层；`claw4j_tool`
的两份迁移跟着走；审批不进来。裁决与代价见 ADR-0055。

| 票 | 事 | 依赖 | 状态 |
| --- | --- | --- | --- |
| 01 | 抽出 `claw4j-toolaccess`，解两处反向依赖，迁移跟着走 | — | resolved |

## 不做什么

- 不改 toolaccess 里任何一行业务逻辑。这一票只做搬迁与解环，行为必须一条不差
  （判据是现有 1104 条用例全绿）。
- 不动 `agent.approval`（14 个类 2115 行）。它管的是「看见了，要不要执行」，
  反向依赖 agent 的四个横切服务，搬出来要么成环要么连锁搬 4 个类。留给以后的 ADR。
- 不重新设计包内结构。现在是平铺的 13 个类，搬过去仍然平铺——`agent` 与 `core` 的
  包里都不套 `impl`，这个模块跟着同一个风格。
