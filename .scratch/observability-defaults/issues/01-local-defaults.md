# 01: local profile 默认把 trace 送到 Jaeger v2 与 Langfuse

**What to build:** 带 `--spring.profiles.active=local` 起应用，Jaeger 由 compose 自动拉起、trace 自动
送进去，不需要再敲 `--claw4j.observability.enabled` 这类参数；Langfuse 那一路同样默认指向本地
`http://localhost:3000`，用不校验 key 的 `langfuse-lite` 就能收到。同时把文档里教的 Jaeger 镜像从
已 EOL 的 v1 all-in-one 换成 v2。

**裁决：** [ADR-0064](../../../docs/adr/0064-local-trace-export-defaults.md)

**Blocked by:** —

**Status:** open

## 做什么

1. **`compose.yaml` 加 jaeger v2**，照现有两个服务的写法：
   ```yaml
   jaeger:
     image: ${CLAW4J_JAEGER_IMAGE:-jaegertracing/jaeger:2.23.0}
     container_name: claw4j-jaeger
     ports:
       - "16686:16686"   # UI
       - "4318:4318"     # OTLP HTTP
   ```
   - **pin 住版本，不用 `latest`**：v1 → v2 的查询 API 与返回结构都是破坏性的，漂版本等于让文档
     随时过期。
   - **不加 healthcheck、不给应用加 `depends_on`**：观测不是业务的前置条件（ADR-0064 里那段
     「为什么不做启动探活」）。
   - 文件头注释里补一行镜像站覆盖的用法（`CLAW4J_JAEGER_IMAGE=docker.m.daocloud.io/...`），
     与 postgres / redis 一致。

2. **`application-local.yml.example`（入库模板）加 observability 段**：
   ```yaml
   claw4j:
     observability:
       enabled: true
       endpoint: http://localhost:4318
       langfuse:
         enabled: true
         endpoint: http://localhost:3000
         public-key: ${LANGFUSE_PUBLIC_KEY:pk-local-dev}
         secret-key: ${LANGFUSE_SECRET_KEY:secret-local-dev}
   ```
   注释要说三件事：① 这两条出口分别去哪儿；② 占位 key 只对 `langfuse-lite` 有效，连自托管/云端
   必须换真 key，否则 401；③ 起 Langfuse 的命令是 `npx -y langfuse-lite serve`。

3. **本地实配 `application-local.yml` 同步加同一段**（该文件不入库，所以模板改了本地不会跟着变）。

4. **`application.yml` 不动**：`${CLAW4J_OBSERVABILITY_ENABLED:false}` 与
   `${LANGFUSE_ENABLED:false}` 保持默认关。生产不猜 collector 地址（ADR-0064 第 4 条）。

5. **`README-testing-capabilities.md` 的 L 节改三处**（按「README 只写现状」的规矩，不写票号与理由）：
   - 起后端那段 `docker run …/jaegertracing/all-in-one:latest` → `docker compose up -d`（已含
     jaeger），并写明 local profile 下后端会随应用自动起来；
   - 「实例命令末尾追加两行」那两行删掉，改成一句「local profile 已默认打开」；
   - 查 trace 的 curl 与解析脚本按 **v2 的 `/api/v3/traces` + OTLP JSON** 重写
     （`query.service_name` / `query.startTimeMin` / `query.startTimeMax`，RFC3339）。

6. **迁移说明**：手起过的 v1 容器要先 `docker rm -f claw4j-jaeger`，否则与 compose 那个抢端口。
   这句进 README 的 L 节，不进 ADR（ADR 是决策，README 是操作）。

## TDD 用例清单

新建 `claw4j-app/src/test/java/io/github/claw4j/app/ObservabilityDefaultsTest.java`。这一组测的是
**配置契约**（把 yml 绑到 `ObservabilityProperties` 上看它判成什么），不是行为——配置写错的症状是
「看着打开了、其实没导」，只有绑定期能抓住。

文件路径注意：surefire 的工作目录是模块目录，所以仓库根的 `compose.yaml` 要用 `../compose.yaml`。

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| local 模板绑定后确实往外导，且指向 4318 | `ObservabilityDefaultsTest#localTemplateExportsToJaeger` | 模板里没有 observability 段，绑定后 `exporting()` 是 false | ❌ |
| 默认 profile 绑完不往外导（生产不猜后端） | `ObservabilityDefaultsTest#defaultProfileDoesNotExport` | 现在就是 false，这条是**守**：防止有人顺手把全局默认改成 true | ❌ |
| local 模板的 Langfuse 三样齐（开关 + 两个占位 key），认证头成型 | `ObservabilityDefaultsTest#localTemplateEnablesLangfuse` | 没有段，`langfuse().exporting()` false | ❌ |
| compose 里的 jaeger 是 v2 且不带 `latest` | `ObservabilityDefaultsTest#composePinsJaegerV2WithoutLatest` | compose 里没有 jaeger 服务 | ❌ |

## 实机验收（不勾进上表）

这些验的是"真的到了后端"，不是"配置绑对了"：

1. `docker rm -f claw4j-jaeger`（收掉手起的 v1）→ `--spring.profiles.active=local` 起应用 →
   `docker ps` 里出现 `claw4j-jaeger`，镜像是 v2，且是 Boot 拉起来的（带 `com.docker.compose.*` label）。
2. 提一句知识型问题 → 等 8 秒 → `curl 'localhost:16686/api/v3/traces?query.service_name=claw4j&
   query.startTimeMin=<RFC3339>&query.startTimeMax=<RFC3339>'` 返回非空 `result.resourceSpans`，
   且里面有 `claw4j.execution.id`。
3. `npx -y langfuse-lite serve` 起着时，同样一轮能在 `localhost:3000` 里看到同一条 trace；
   **没起时不打 401、也不静默**，是一条点名的导出失败日志——这一条要对照着看，确认失败是可见的。
4. `./scripts/verify.sh` 全绿。

现场材料放 `docs/acceptance/2026-12-02/jaeger-v2/`（不入库，与其它现场一致）。

## 缺口

- **v2 会不会收 logs 没验**：实测 `/v1/logs` 是 404，与 v1 相同，所以 `logs-endpoint` 继续留空；
  但 v2 是 OTel Collector 发行版，配上 `logs` pipeline 可能能收——本票不碰，等真要用事件时再看。
- **Langfuse 不进 compose**：`langfuse-lite` 是 npm 包（要 node），自托管要 clickhouse + redis +
  minio 一整套。所以 Langfuse 是"配好了、要自己起后端"，与 Jaeger 的"自动起来"不一样，
  这个不对称是 ADR-0064 明确接受的代价。
- **`application-local.yml` 不入库**：改模板不会改本地那份，两边要手动同步。这条不改（那个文件里
  有真实的人与 key）。
