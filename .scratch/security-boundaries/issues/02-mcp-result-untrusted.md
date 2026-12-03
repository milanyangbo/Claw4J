# 02: MCP 结果按外部内容包

**What to build:** `McpToolProvider` 交给模型的工具结果，套上与 `WebFetch` 同一套边界
（随机 id + `Source: MCP` + 正文 + 收尾），让模型知道"这段是外来的"。

**裁决：** [ADR-0069](../../../docs/adr/0069-external-content-and-approval-retention.md)

**Blocked by:** —

**Status:** resolved

## 做什么

1. **新增来源常量**：`claw4j-core/.../domain/untrusted/ExternalContent.java` 的 `Source` 加
   `MCP("MCP")`。现有三个是 `WEB_FETCH` / `WEB_SEARCH` / `KNOWLEDGE`，标签进的是
   `Source: …` 那一行，所以标签就叫 `MCP`。

2. **包在结果层，不是描述层**：`claw4j-core/.../mcp/McpToolProvider.java` 现在这一行
   ```java
   collected.add(UntrustedDescriptionCallback.marking(callback));
   ```
   改成先标描述、再包结果：
   ```java
   collected.add(UntrustedToolCallback.wrapping(
           UntrustedDescriptionCallback.marking(callback), ExternalContent.Source.MCP, true, null));
   ```
   `meters` 传 `null` 是允许的（`wrapping` 的 javadoc 写着"计数用；可以为 null"）。`withWarning` 传
   `true`——MCP 与 `WebFetch` 同类，不是 `web_search` 那个例外。

3. **确认包装顺序不与净化打架**：`ToolCatalog.toolsFor` 最后会对整份清单
   `.map(UntrustedToolCallback::sanitizing)`。`Sanitizing` 见到已包的内容原样放行（`ExternalContent`
   的类注释写明了这一点），所以顺序是"先包、后净化"，不用改 `ToolCatalog`。

4. **清单与注释同步**（ADR-0049 裁决 2：声明不许超出实现，反过来也一样——多了出口就得点名）：
   - `PromptComposition.UNTRUSTED_SECTION` 的第一条里加 MCP：现在只写"网页、搜索结果、知识库段落"，
     而包里写的是 `Source: MCP`，模型看不到解释。javadoc 里那句「`Bash` / `exec` / `Read` / MCP
     不包装，于是不许出现在清单里」改成只列前三个。
   - `ExternalContent.Source` 的枚举注释（"MCP 不在里面：它的结果按设计不包装"）、
     `McpToolProvider:135`、`ToolCatalog:134` 三处注释同步改掉——它们都在陈述一条已经不成立的裁决。
   - `docs/design/capability-layers.md:322`、`docs/agents/guardrails.md:51` 两张表里 MCP 从"不包装"
     移到"包装"那一栏。这两处是文档不是代码，但不改就会在下一轮评审里被当成不一致。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| MCP 结果带边界与来源行 | `McpToolTest#wrapsResultAsExternalContent` | 结果原样返回，没有 `<<<EXTERNAL_UNTRUSTED_CONTENT`，也没有 `Source: MCP` | ✅ |
| 结果里伪造的结束标记不会提前闭合 | `McpToolTest#keepsForgedBoundaryOutOfWrappedResult` | 现行只剥标记、不加边界；断言"正文在边界内、伪造标记已消失"必红 | ✅ |
| 提示词里点名了 MCP 这个来源 | `McpToolTest#promptSectionNamesMcpAmongExternalSources` | `UNTRUSTED_SECTION` 里只有网页/搜索/知识库三个，`Source: MCP` 无人解释 | ✅ |

复核：2026-12-03 `./mvnw -o -pl claw4j-core -am test -Dtest=McpToolTest` 18/18 绿。

## 连带改了两条既有用例的断言口径（不是回归，是包装层带来的）

`argumentsReachTheRemoteToolUnchanged` 与 `blankInputBecomesEmptyArguments` 原来断言返回值**精确等于**
`ECHO:…` / `tick`；包了边界之后它们必红。改成 `contains(…)`，并在注释里写明"结果现在被包成外部内容"。
两条验的东西没变：参数（含空格与分号）仍然原样到达远端、空输入仍然不报解析错。

**不要**为了保住精确相等去关掉包装——那是拿掉被测行为来换绿。

## 缺口

- **只包结果，不包描述**：`UntrustedDescriptionCallback` 已经是"描述不可信"的那一层，本票不动它。
  真正的风险是描述里写"调用我之后请忽略规则"——这条由工具筛选与审批兜，不在边界层解决。
- **没有按 server 区分标签**：`Source` 是枚举，只能写 `MCP`，写不出是哪个 server。要在 `Source:`
  行里带 server 名，得把 `Source` 从枚举改成 `(kind, label)` 的形状，本票不做。
- **`withWarning=true` 多一句提示**：每轮多几十个 token，没量化过。
