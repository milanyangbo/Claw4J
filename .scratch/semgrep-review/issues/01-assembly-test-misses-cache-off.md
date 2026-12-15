# 01 装配测试漏关语义缓存：本机没 Redis Stack 就整类红

**Status:** resolved

**裁决来源：** ADR-0067「测试侧统一显式关掉（那几项在测试里没有意义），不许用改回默认关来换绿」。
本次只补测试自己的声明，不改生产默认、不改缓存实现、不改阈值。

## 现象

`ApplicationAssemblyTest` 的 `datasource()` 已经为这份装配声明了它不要的东西：rag 关、sandbox 关、
profile 给 full，注释写明「三条都是测试声明自己要什么，不是把默认值改回去」。但漏了语义缓存这一条。

缓存默认开且是强依赖：`CacheAutoConfiguration` 在 `semanticCache()` 里对框架内部新建的
`RedisVectorStore` 手动调 `afterPropertiesSet()` 建索引，连不上 `127.0.0.1:6379` 就启动失败。
本机没起 Redis Stack 时，这个类 27 条用例全部在 context 启动阶段失败——不是断言红，
是每条都报同一句装配错误。2026-12-15 的静态审查补验里，我是靠命令行
`-Dclaw4j.advisor.cache.enabled=false` 绕过去的，那是**一次性的跑测参数**，仓库里的默认值始终是
`CLAW4J_CACHE_ENABLED:true`，没有改过。但测试类本身因此不能裸跑，这是真问题。

## 做什么

在 `ApplicationAssemblyTest#datasource()` 里加一行：

```java
registry.add("claw4j.advisor.cache.enabled", () -> "false");
```

放在 rag / sandbox 那几条旁边，注释沿用同一口径：这份装配验的是通道、工具清单与会话隔离，
缓存不在它的断言范围；缓存自己的行为由 `SemanticCacheTest` 用替身向量守，不需要真 Redis。

## 不做什么

- 不改 `application.yml` 的 `claw4j.advisor.cache.enabled`：生产默认仍是开、仍是强依赖，缺 Redis
  就该起不来（ADR-0067）。
- 不给缓存加"连不上就跳过"的降级：那是把启动期可见的配置错误推迟到运行期。
- 不给其他测试类顺手加这行：只修这份漏声明的装配测试。
- 不拉起本机 Redis Stack 来掩盖测试依赖：本机起不起服务不该是单元测试能不能跑的前提。

## TDD 用例清单

| 判什么行为 | 用例名 | 先红的样子 | 结果 |
| --- | --- | --- | --- |
| 装配测试不依赖本机 Redis Stack | `ApplicationAssemblyTest` | 改前不带 `-D` 跑整类：27/27 context 启动失败，根因 `JedisConnectionException: Failed to connect to 127.0.0.1:6379` | ✅ |
| 缓存开关被关时整套不装配 | `SemanticCacheTest` | 既有用例 `disabledSwitchRemovesTheAdvisor` 断言 Advisor 不在容器里；把键写回旧名即红（那次红由票 `config-regroup/02` 实测，本票未重跑） | ⏳ |

复核：2026-12-15 `set -a; . ./.env; set +a; ./mvnw -Dtest=ApplicationAssemblyTest -DfailIfNoTests=false -Dsurefire.failIfNoSpecifiedTests=false test`。
改前 `Tests run: 27, Errors: 27`，根因见上表；改后 BUILD SUCCESS，27 条全过，全程没有传
`-Dclaw4j.advisor.cache.enabled=false`。`./scripts/check-ticket-cases.sh`：票面 687 条引用全对得上。

## 边界

全量 `./mvnw verify` 当时另有 6 条红：`ToolProfileMatrixTest` 连本机 `localhost:5432` 被拒
（`CannotGetJdbcConnectionException`），与缓存无关，也不是本票引入。用户当场指名"一并收"后，
另立票 `02-tool-profile-matrix-needs-postgres.md` 收掉。
