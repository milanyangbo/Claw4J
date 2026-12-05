# 重建基线：greenfield 重写，Spring AI 2.0.2 + Spring Boot 4.1.2 + JDK 21

---
status: accepted
date: 2026-10-22
---

Claw4J 的 1.x 版本（Spring AI 1.0.0-M6，6793 行，零测试）存在三类无法增量修复的问题：工具调用靠 LLM 输出 `CALL_SKILL:` 文本再 `indexOf` 解析、脚本执行无沙箱、构建配置自相矛盾（`pom.xml` 属性写 21 / compiler plugin 写 17 / `<executable>` 指向不存在的路径）。我们选择冻结旧代码作为 before 对照，新代码从零构建在 Spring AI 2.0.1 上，而不是原地升级。

## Considered Options

**原地渐进迁移（1.0.0-M6 → 2.0.1）**
否决。升级路径上有两处泥潭：Jackson 2 → 3 的全量序列化行为变化，以及 Boot 3 → 4 的配置属性重命名；而旧代码的收益（字符串协议的工具调用、反射 hack 的向量库）本身就是要被删掉的东西。为删掉的代码付迁移成本不划算。

**Spring AI 2.1.0-M1（Boot 4.2）**
否决。2.1 的增量（structured message parts、OpenAI Responses API）不在本项目主线能力上，而用里程碑版本构建面试项目，无法回答"为什么不上 GA"。等 GA 再评估。

**greenfield 重写（采纳）**
代价是要重新实现一遍已有功能，但换来：不受旧结构约束的模块划分；before/after 本身就是最有说服力的迁移证据；从第一行代码起就带上测试。

## Consequences

- 旧代码打 tag 冻结，不再修改。README 明确标注它是 before 版本。
- 版本基线锁定：**Spring AI 2.0.2**（2.0.x 最新 GA 补丁）、**Spring Boot 4.1.2**、Spring Framework 7、JDK 21、Jackson 3、JSpecify 空安全注解。社区包：`spring-ai-agent-utils` **0.13.0**、`spring-ai-session` BOM **0.10.0**。以上坐标均已对 Maven Central 校验存在。
- `spring-ai-agent-utils` 0.13.0 编译期对齐的是 `spring-ai-client-chat` 2.0.1（provided 作用域，不参与传递依赖），与 2.0.2 同属 2.0.x 补丁线，不构成版本冲突；若后续出现二进制不兼容，回退到 2.0.1。
- 2.0.2 的 BOM 里出现了 `spring-ai-tool-search-advisor` 等新模块（工具检索：不把所有工具塞进提示词，按需检索工具）。它与本项目的场景数量问题直接相关，M2 评估是否接入。
- 旧仓库的 29 个脚本场景不整体迁移（见 ADR-0003）；只挑 8 个代表性场景按新架构重做，其余 21 个删除。
- 迁移期的典型故障（Options 类型 `ClassCastException`、MCP 注解包路径变更）在新代码中提前规避：统一走 `ChatClient` 高层 API，不直接操作 `ChatModel`。

## 修订（2026-12-05）：基线升到 Spring AI 2.1.0

**为什么现在升。** 2.1 给了官方的人工确认原语（`ToolCallConfirmationRequiredException` /
`ToolCallDecisions`），而本仓库的"待批"一直在借 `ToolCallLimitExceededException` 那条停止路径
——注释里早就写着"等框架给出真正的中断原语就换过去"。这是升级的唯一驱动力；不是"有新版本就升"。

**新基线。** Spring AI **2.1.0**（GA）、`spring-ai-agent-utils` **0.14.0**（它编译期对齐 2.1.0）、
会话存储从社区的 `spring-ai-session` 0.10.0 并入主 BOM 的 `spring-ai-session*` 2.1.0。
原 ADR 里"2.1.0-M1 否决、等 GA 再评估"那条就此兑现。

**代价（明码标价的三条）：**

1. **会话表结构变了。** `ai_session` 不再有 `user_id`（归属进 metadata，按属性查走 `ai_session_index`）；
   事件表的 `message_data` 改名 `payload` 并多了 `event_type`；压缩不再"归档"早期事件
   （`archived` 列没了），而是插一条 `COMPACTION` 边界、原文留在表里。已有库要迁移（V12），
   这是这次升级最大的一块工作，不是换个版本号。
2. **检索入口拆了。** 关键词不再是 `EventFilter` 的一部分，搬到了只支持单会话的 `EventQuery`。
   本仓库的跨会话召回因此继续自己持有 SQL，把查询形状对齐 `EventQuery` 的维度——
   这条不是"没跟上框架"，是框架没有跨会话入口。
3. **记忆与轮次拆成两个 advisor。** 压缩从 `SessionMemoryAdvisor` 移到 `SessionTurnAdvisor`，
   策略换成窗口式（`WindowCompactionStrategy` + `ChatModelSummarizer`）。语义缓存的
   `SemanticCacheAdvisor` 也从构造器改成 builder，并强制给一个范围解析器——原来"上下文哈希"
   由框架内部算，现在必须由应用说清"一条缓存属于谁"。

**回退路径。** 三个版本号改回去，并回滚 V12（它没有反向脚本）。旧库的备份要在升级前留一份；
V12 删列的那几步不可逆。

## 修订（2026-12-05 晚些时候）：十二份迁移合并成一份全库基线

**用户裁决**：把所有表按最新版本合并，保留最新形状，去掉历史与解释性内容。

**做法。** 以升级后的真实库结构为准，写出一份 `V1__schema.sql`（结构，含六个 schema）与
`V2__seed.sql`（示例业务种子）。原十二份（sales 2 + agent 6 + toolaccess 2 + governance 2）
全部删除；`claw4j-session` 的 2.1 形状直接建在 `ai_session` / `ai_session_event` 上，
V11 的 `elevated` 词表与 `detail` 列直接写进 `audit_event` 的约束——不再有"建了再 alter"。

**先验后改**：新旧两套在空库上各建一次，逐项比对列 / 约束 / 索引 / 列注释，四处差异均为 0，
之后才删旧文件。

**代价（三条）：**

1. **基线从此不可改**。合并的前提是本仓库没有"已部署的库"要守校验和；演示库在合并后重建。
   以后新增结构一律追加号更大的文件，`V1` 一份就是终稿。
2. **ADR-0055 判据二撤销**（模块自带 DDL），见那份 ADR 的修订。
3. **库失去了跨版本演进史**：`V11`/`V12` 里那些"为什么当时要这么改"只有 ADR 与票面还留着，
   SQL 里不再有。注释（`COMMENT ON`）保留——那是库的元数据，`PersistenceSchemaTest` 有一条
   用例专门读它防漂移。
