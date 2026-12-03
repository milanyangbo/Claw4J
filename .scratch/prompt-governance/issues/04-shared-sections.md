# 04: 通用段落改成引用（`sections`），提示词字节不许变

**What to build:** 人设 front matter 加 `sections:`，引用若干 markdown，拼在正文之后、外部内容声明之前；
把 `assistant.md` 的六节通用规矩搬到 `examples/agents/shared/` 下。**迁移后拼出来的稳定段与迁移前逐字相同。**

**裁决：** [ADR-0070](../../../docs/adr/0070-prompt-asset-fingerprint-and-sections.md) 裁决一

**Blocked by:** —

**Status:** resolved

## 做什么

1. **`Persona` 加 `sections`**（`claw4j-core/.../persona/Persona.java`）：
   - record 多一个 `List<String> sections` 字段，`LIST_KEYS` 加 `"sections"`；
   - `parse` 里照 `glossary` 的写法取 `frontMatter.items("sections")`；
   - 构造器校验：引用为空串一律失败（空引用拼出来是一段空白，模型读到的是"这里本来应该有规矩"）。
2. **`PromptSection` 值类型**：`record PromptSection(String source, String text)`，与 `GlossarySection` 同形。
3. **`PersonaCatalog`**：
   - `Catalog` 加 `List<PromptSection> sections`；
   - 加 `sectionsOf(root, persona)`，与 `glossaryOf` 同一套失败姿势：**读不到就启动失败**，消息里
     点名人设、引用、绝对路径，并写清后果（"引用的段落不在，这个 agent 少了那几条规矩，而它会照旧回答"）；
   - `single(...)` 也要带上 sections（装配期的默认人设走这条路，不带的后果是两条路拼出两份提示词）。
4. **`PromptComposition`**：`composeParts(persona, sections, glossary, now)`，稳定段按
   `正文 → sections（每段前空两行）→ UNTRUSTED_SECTION → 口径` 拼。
5. **搬家**（`examples/agents/`）：
   - `shared/working-style.md`：怎么接活、用手里的工具、数字怎么报；
   - `shared/house-rules.md`：记忆、边界、回答的样子；
   - `assistant.md` 只留 front matter（加 `sections:` 两行）与「# 你是谁」一节。
   搬的字一个不改，连标题层级与空行都不改——判据是下面第一条用例。
6. **`AgentContextAdvisor`** 多收一个 `List<PromptSection>`，构造器与 `AgentAutoConfiguration` 的装配点
   各改一处。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 迁移后稳定段与旧正文逐字相同 | `PersonaSectionsTest#migrationKeepsTheComposedPromptByteIdentical` | `Persona` 不认识 `sections`，搬完家后提示词少了六节 | ✅ |
| sections 按声明顺序拼在正文之后 | `PersonaSectionsTest#sectionsFollowTheBodyInDeclaredOrder` | 同上 | ✅ |
| 引用读不到就启动失败，消息点名文件 | `PersonaCatalogTest#missingSectionFailsAtStartup` | 现在静默当成"没有这一段" | ✅ |
| 引用写成空串也失败 | `PersonaCatalogTest#blankSectionReferenceFails` | 空引用拼出两行空白 | ✅ |
| 不写 `sections` 与今天完全一致 | `PromptCompositionTest`（原有 17 条全部传空 sections 仍绿） | 改签名后老用例覆盖 | ✅ |

第一条是这一票的全部风险：搬家最容易悄悄改一个标题层级、少一个空行，而模型读到的差异没人看得出。

复核：2026-12-03 `./mvnw -o -pl claw4j-app -am -Dtest=PersonaSectionsTest test`（3/3 绿，
第一条比的是搬家前那份正文的字节）与 `-Dtest=PersonaCatalogTest`（20/20 绿）。

## 缺口

- **人设不能覆盖共享段里的某一条**：sections 只能追加，不能否决。要否决得拆得更细（每节一份文件 +
  人设声明覆盖），现在只有一份人设，不为此付代价。
- **sections 不进子 Agent**：子 Agent 的系统提示词是 `definition.systemPrompt() + UNTRUSTED_SECTION`，
  没有 sections 也没有口径。要不要让子 Agent 也读共享段，得先有第二个共享段使用者，本票不做。
