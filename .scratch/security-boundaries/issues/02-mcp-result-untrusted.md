# 02: MCP 结果按外部内容包

**What to build:** `McpToolProvider` 交给模型的工具结果，套上与 `WebFetch` 同一套边界
（随机 id + `Source: MCP` + 正文 + 收尾），让模型知道"这段是外来的"。

**裁决：** [ADR-0069](../../../docs/adr/0069-external-content-and-approval-retention.md)

**Blocked by:** —

**Status:** open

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

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| MCP 结果带边界与来源行 | `McpToolTest#wrapsResultAsExternalContent` | 结果原样返回，没有 `<<<EXTERNAL_UNTRUSTED_CONTENT`，也没有 `Source: MCP` | ❌ |
| 结果里伪造的结束标记不会提前闭合 | `McpToolTest#keepsForgedBoundaryOutOfWrappedResult` | 现行只剥标记、不加边界；断言"正文在边界内、伪造标记已消失"必红 | ❌ |

复核：待跑

## 缺口

- **只包结果，不包描述**：`UntrustedDescriptionCallback` 已经是"描述不可信"的那一层，本票不动它。
  真正的风险是描述里写"调用我之后请忽略规则"——这条由工具筛选与审批兜，不在边界层解决。
- **没有按 server 区分标签**：`Source` 是枚举，只能写 `MCP`，写不出是哪个 server。要在 `Source:`
  行里带 server 名，得把 `Source` 从枚举改成 `(kind, label)` 的形状，本票不做。
- **`withWarning=true` 多一句提示**：每轮多几十个 token，没量化过。
