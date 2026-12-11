# 02 旧数据里用户原话带"问题："，被外壳回退切掉一半

**Status:** resolved

**裁决来源：** 无需 ADR。只改读侧回退的定位方式，从"找最后一个分隔符"改成"按外壳结构走"，不改任何存储、契约或公开接口。

## 问题

审查报告 `../2026-12-11-delegate-review.md` 的低级发现。`JdbcSessionQuery.unwrapKnowledgeShell()`（约 198 行）处理本票之前落库、metadata 里没有原话的行：它先认外壳头与结尾的"回答："，再用 `lastIndexOf("\n\n问题：")` 找问题前缀。

外壳是 `头 + 资料 + 用法 + \n\n问题： + 原话 + \n\n回答：`。"问题："这个分隔符**不止外壳有**——用户原话里也能写。取最后一个，取到的就是原话里的那个，前面的话被当成"资料"丢掉。

已复现：原话 `"先看这张表\n\n问题：再看那张表"`，切出结果只有 `"再看那张表"`。现有测试 `plainTextIsLeftAlone` 只覆盖"整段就是用户原话"（不以外壳头开头，根本不进回退），没覆盖"外壳 + 原话里带分隔符"。

新数据优先取 metadata 里的 `USER_TEXT`，不走这条路，所以只影响存量行。但存量行一旦命中就是静默丢字，不会报错。

## 做什么

- 按外壳结构定位问题前缀：从外壳头之后，先跳过资料段与用法段，再取第一个"问题："前缀；而不是从尾部倒着找。
- 外壳的确切形状（`RagAutoConfiguration`）：头以"下面是从内部知识库里检索到的资料"开头，资料夹在两条 `---------------------` 之间，接着空行 + `用法：`，最后 `\n\n问题：{query}\n\n回答：`。
- 判据仍保留"认头、认尾、认到分隔符"三条，缺一条就原样返回，宁可露出外壳也不切掉用户的话。
- 加一条用例：外壳 + 原话自带 `\n\n问题：`，断言切出的仍是完整原话。

## 不做什么

- 不改 metadata 优先的路径，不改 `visibleUserText` 对非 USER 消息的行为。
- 不引 `RagAutoConfiguration` 的模板常量进本模块：读侧不依赖 RAG 模块，判据按结构写在这里（和现有 `KNOWLEDGE_SHELL_*` 常量的理由一致）。
- 不改标题生成、`clamp`、游标等无关逻辑。

## TDD 用例清单

| 判什么行为 | 用例名 | 先红的样子 | 结果 |
| --- | --- | --- | --- |
| 外壳里原话自带分隔符，仍切出完整原话 | `SessionMetadataTest#legacyShellKeepsDelimiterInUserText` | 当前 `lastIndexOf` 实现下只返回后半句，红 | ✅ |
| 普通外壳回退仍正确（回归） | `SessionMetadataTest#legacyShellIsUnwrapped` | 已有用例，改动破坏了它就红 | ✅ |
| 用户自己写的整段原话不被改动（回归） | `SessionMetadataTest#plainTextIsLeftAlone` | 已有用例，改动破坏了它就红 | ✅ |

复核：2026-12-11 `./mvnw -o -q -pl claw4j-agent -am test -Dtest=SessionMetadataTest -Dsurefire.failIfNoSpecifiedTests=false`（EXIT=0，新增用例与两条回归用例全绿）。改法按外壳结构走：跳过资料段两条分隔线，再取其后第一个「问题：」；当前实现下新用例先红（只切出后半句），改后绿。
