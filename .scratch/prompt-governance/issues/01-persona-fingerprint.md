# 01: 人设指纹：改一个字就能看出来

**What to build:** 稳定段的 sha256 前 8 位，启动日志打出来，每轮挂在 ChatClient span 的
`claw4j.persona.hash` 上。

**裁决：** [ADR-0070](../../../docs/adr/0070-prompt-asset-fingerprint-and-sections.md) 裁决二

**Blocked by:** [04](04-shared-sections.md)（指纹要覆盖 sections 的内容）

**Status:** resolved

## 做什么

1. **算**：`PromptComposition.fingerprint(persona, sections, glossary)` —— `sha256(稳定段)` 的前 8 位。
   稳定段本来就不含时间，所以这个值跨天不变；复用它而不是另拼一份，是为了"指纹"与"实际发出去的
   提示词前半段"永远同一处算。取 8 位是给人念的长度：16 位在日志里没人会逐字比，8 位够避开碰撞。
2. **日志**：`AgentAutoConfiguration` 那一行人设日志末尾加 `；人设指纹 <8 位>`。
3. **span**：`ContextKeys` 加 `PERSONA_HASH = "claw4j.persona.hash"`；`AgentContextAdvisor` 拼装后
   把它写进请求上下文（`request.mutate().context(...)`），`LlmContentObservationHandler` 在
   ChatClient 那一层读出来打 tag。取不到就不写这一格——不编空串。
4. **不碰**技能与工具：技能已经有 `SkillTrust` 的目录摘要，工具清单有 `claw4j.tools.digest`。
   再加一个"总指纹"会把三件独立的事糊成一个数，反而不能回答问题。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 同内容同指纹、跨天不变 | `PromptCompositionTest#stableAcrossCallsAndDays` | 方法不存在 | ✅ |
| 人设正文改一个字指纹就变 | `PromptCompositionTest#bodyEditChangesIt` | 同上 | ✅ |
| 改共享段（sections）指纹也变 | `PromptCompositionTest#sectionEditChangesIt` | 同上 | ✅ |
| 改口径指纹也变 | `PromptCompositionTest#glossaryEditChangesIt` | 同上 | ✅ |
| 指纹落成 span 属性 | `PersonaHashContextTest#putsFingerprintIntoRequestContext` | 属性名不存在 | ✅ |

复核：2026-12-03 `./mvnw -o -pl claw4j-core -am -Dtest=PromptCompositionTest test`（23/23 绿，其中 6 条是指纹）与
`./mvnw -o -pl claw4j-agent -am -Dtest=PersonaHashContextTest test`（3/3 绿）。
span 那一格只验到"上下文里有这个值"：真正落到 span 上由 `LlmContentObservationHandler` 做，
那一步没有单测（它要一条真 span），端到端验法是 L 节看 Jaeger。

## 缺口

- **指纹不覆盖技能与工具**：一轮的答案变了，指纹相同只能说明"人设没变"，不能说明"输入没变"——
  那个问题归 `claw4j.prompt.sha256`（整份提示词，含历史与检索结果）。
- **启动日志那一行是被 grep 的**：`docs/acceptance/` 下几份历史记录粘过原文，改格式后它们对不上。
  历史记录不回改，新跑的按新格式写。
