# 02 工具画像矩阵依赖本机环境：全量 verify 里 6 条红

**Status:** resolved

**裁决来源：** ADR-0067（默认全开，缺依赖就起不来；测试侧自己声明依赖，不改回默认关）。
做法照 `ApplicationAssemblyTest` 已经在用的 Testcontainers Postgres，不自造新形态。

## 现象

全量 `./mvnw verify` 里 `ToolProfileMatrixTest` 6 条全部 context 启动失败，根因链：

```
chatClient → toolIndex → "工具向量表 claw4j_tool.tool_index 建不出来"
          → CannotGetJdbcConnectionException: Connection to localhost:5432 refused
```

这份测试已经显式关了 rag 与沙箱，却让 `toolIndex` 去连 `application.yml` 默认的
`localhost:5432`。本机没起 Postgres 就整类红——不是断言红，与画像边界本身无关。
补上自带库之后暴露了**第二个失败点**：`semanticCacheAdvisor → semanticCache →
JedisConnectionException: Failed to connect to 127.0.0.1:6379`。这一层同样漏声明，
与票 01 同一口径。两处都在本票收掉，收完之前 6 条一条都起不来。

## 做什么

- 照 `ApplicationAssemblyTest` 的现成写法，让这份测试自己带库：
  `PostgreSQLContainer("pgvector/pgvector:pg16")` + `static { POSTGRES.start(); }`，
  在同一个 `@DynamicPropertySource` 里覆盖 `spring.datasource.url/username/password`
  与 `spring.flyway.enabled=true`，让迁移建出 `claw4j_tool.tool_index`。
- 同一处补 `claw4j.advisor.cache.enabled=false`：画像矩阵不问"这个问题问过没有"，
  命中行为由 `SemanticCacheTest` 守。

## 不做什么

- 不改生产默认：`claw4j.persistence.enabled`、hybrid 索引与 `CLAW4J_CACHE_ENABLED:true`
  都不动，强依赖语义也不动（ADR-0067）。
- 不把 `tool-search.index` 改成 lucene 来绕开库：那会让这份测试验的不是真实装配形态。
- 不改 6 条画像断言（`visibleIn` 的输入仍是真实 `ToolCatalog` 清单）。

## TDD 用例清单

| 判什么行为 | 用例名 | 先红的样子 | 结果 |
| --- | --- | --- | --- |
| 画像矩阵不依赖本机 Postgres 与 Redis | `ToolProfileMatrixTest` | 改前 6/6 context 失败，先是 `Connection to localhost:5432 refused`；补库后仍 6/6 失败，变成 `JedisConnectionException: 127.0.0.1:6379` | ✅ |
| 画像边界断言仍然成立 | `ToolProfileMatrixTest` | 改后 6 条全过；既有断言本身若把 `messaging` 的 `doesNotContain("Bash")` 反过来写就红（反向红这次没重跑） | ⏳ |

复核：2026-12-15 `set -a; . ./.env; set +a; ./mvnw -Dtest=ToolProfileMatrixTest -DfailIfNoTests=false -Dsurefire.failIfNoSpecifiedTests=false test`。
两阶段红都实测过（各 6/6 Errors）；两处都补齐后 BUILD SUCCESS，6 条全过。
全量 `set -a; . ./.env; set +a; ./mvnw verify` 同日复跑：BUILD SUCCESS，13 个模块全绿、
Jacoco 覆盖率门槛通过，全程没传 `-Dclaw4j.advisor.cache.enabled=false`；本机 6379 与 5432 都没起服务，
库由 Testcontainers 自带。
