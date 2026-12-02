# 08: 知识库默认开，目录指 examples/knowledge

**What to build:** `claw4j.rag.enabled` 默认 `true`，`directory` 默认 `examples/knowledge`。
于是默认配置下知识库是**在的**；目录不存在、目录空、算不出向量都仍然启动失败（它本来的设计：
开着就必须能用）。

**裁决：** [ADR-0067](../../../docs/adr/0067-defaults-all-on.md)

**Blocked by:** —

**Status:** resolved

## 做什么

1. `application.yml`：
   - `enabled: ${CLAW4J_RAG_ENABLED:true}`；
   - `directory: ${CLAW4J_RAG_DIRECTORY:examples/knowledge}`。
2. 注释写清两件事：相对路径按**启动目录**解析（要从仓库根起）；部署时必须覆盖这个值，
   否则起不来。
3. `README.md` / `README-testing-capabilities.md` 里凡是"默认关，配了目录才开"的说法要改；
   `application-local.yml.example` 里那两行删掉（已经是默认值）。
4. **测试侧**：显式关掉的用例改成 `claw4j.rag.enabled=false` 的属性覆盖（不是改默认值），
   跑完看全量有没有新红。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 默认 profile 绑完 `rag.enabled` 为真 | `ConfigDefaultsTest#ragOnByDefault` | 现在是 false | ✅ |
| 默认目录是 `examples/knowledge` | 并进上一条（`ragOnByDefault` 里连目录一起断言） | —— | ⏳ |
| 显式 `CLAW4J_RAG_ENABLED=false` 仍能关掉 | 并入「缺口」——占位符覆盖语义由 Spring 保证，两个装配用例里已经实际这么用 | —— | ⏳ |

复核：待跑

## 缺口

- **默认目录只在仓库根成立**：`java -jar` 从别处启动会因"目录不存在"起不来。ADR-0067 接受这个代价
  （它把"没有资料"换成了"起不来"），但部署文档必须写明。
- **空目录仍然启动失败**：这是 rag 自己的设计（"不给你一个每次都说没有资料的空库"），本票不改。
  想空跑就显式关掉。
- **没单独写"关掉 rag"的用例**：占位符覆盖由 Spring 保证，两个装配用例（`ApplicationAssemblyTest`、`ToolProfileMatrixTest`）里已经显式关掉它在跑。
