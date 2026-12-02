# ADR-0064：本地默认把 trace 送进 Jaeger v2 与 Langfuse

**日期**：2026-12-02
**状态**：accepted

## 背景

链路早就通了，两个远端出口也都实现完整（通用 OTLP + Langfuse，含 `/api/public/otel/v1/traces`
路径与 Basic 认证）。但 `claw4j.observability.enabled` 与 `claw4j.observability.langfuse.enabled`
默认都是 false，要看到一条 trace 得记两件事：起后端，再把这两个参数敲对。

后果不是"少看一眼"，是**该看的时候看不见**：

- 本机有一个 `claw4j-jaeger` 容器已跑三天（v1 all-in-one，按 `README-testing-capabilities.md`
  那条 `docker run` 起的），Jaeger 里也确实有过 `claw4j` 服务的数据；但每次启动都要手敲
  `--claw4j.observability.enabled=true --claw4j.observability.endpoint=…`，忘了就是一轮空白。
- `docs/acceptance/2026-12-02/rag-rerun/README.md` 记的缺口「L8 的 span 属性没在 Jaeger 里逐条
  复看」，根因就在这里：后端起着，应用没往里发。
- 同一份 README 教的镜像 `jaegertracing/all-in-one:latest` 已经退役：**Jaeger v1 于 2025-12-31
  EOL**，all-in-one 在 Docker Hub 标了 deprecated，v1.76 是归档的最后一线。按文档起的后端是一个
  不再有安全补丁的件。

## 可选方案

| 方案 | 形态 | 代价 |
| --- | --- | --- |
| A. 全局默认打开 | `application.yml` 两个 enabled 改 true、`endpoint` 默认 `localhost:4318` | 每个生产部署默认带一个连不上的出口：没起 collector 时 `BatchSpanProcessor` 每 5 秒一批导出失败，日志被刷；Langfuse 的 key 是账号凭据，没有可提交的默认值，默认打开等于每次启动一条 WARN |
| B. local profile 默认打开，compose 一并给出后端 | 本地地址写进 local profile，后端进 compose；生产与单测不受影响 | "默认"只在 local 成立：不带 profile 的 `java -jar` 仍然关着 |
| C. 保持手动 | 零改动 | 每换一个环境重敲一遍；上面那个缺口继续挂着 |

## 裁决

**用 B。** 四条：

1. **`compose.yaml` 加 jaeger，用 v2 不是 v1。** 镜像
   `${CLAW4J_JAEGER_IMAGE:-jaegertracing/jaeger:2.23.0}`，照 postgres / redis 的写法留镜像站覆盖口。
   v2 的理由不是"新"：v1 已 EOL；v2 是 OTel Collector 的发行版，OTLP 原生默认开
   （`COLLECTOR_OTLP_ENABLED` 这个变量在 v2 里已经不存在）、单二进制、UI 与 4318 端口不变。
   实测：UI 200、`POST /v1/traces` 200、`POST /v1/logs` 404（与 v1 相同——yml 里那句注释在 v2
   上仍然成立）。
2. **加进 compose 就是"自动打开"。** local profile 已经开着 `spring.docker.compose.enabled: true`
   且 `lifecycle-management: start-and-stop`，Boot 会把 compose 里的服务一起拉起、退出时收掉。
   所以「默认打开」的完整含义是：`--spring.profiles.active=local` 这一条参数，后端自己起来，
   不用另开终端。
3. **local profile 写明两个出口**（`application-local.yml.example` 与本地实配各一份）：
   `observability.enabled: true` + `endpoint: http://localhost:4318`；
   `langfuse.enabled: true` + `endpoint: http://localhost:3000` + 占位 key。
   占位 key 有实际作用而不是摆设：`langfuse-lite` 不校验 key，`npx -y langfuse-lite serve`
   起来就能收到；连自托管或云端时必须换真 key，否则 401——这句写进注释。
4. **全局 `application.yml` 保持默认关。** 生产部署的 collector 地址不可能猜，默认指向 localhost
   等于给每个部署埋一个连不上的出口。这不是"少做一步"，是这一层唯一诚实的默认值。

### 为什么不做启动探活

`AGENTS.md` 有一条「开关打开就要校验它的前置条件，缺了启动失败」。这里**不适用于 collector 在不在**，
理由要写清楚，免得下次有人照那条规则来改：

那条规则针对的是**静默少一段**——重排缺凭据就默默跳过，症状与"文档里没写"一模一样。这里不静默：
导不出去时 OTel 自己会持续打 `Failed to export spans`，是可见的失败。而反过来把 collector 做成启动
前置条件，就是把「观测」变成「业务的单点」：observability 后端挂掉时业务服务也起不来，这与它存在的
意义相反。**开关的前置条件在这里是"端点非空"（`exporting()` 已在判），不是"端点活着"。**

## 代价

- **v1 → v2 的查询 API 是破坏性的。** v1 是 `GET /api/traces?service=…`、返回
  `{"data":[{"traceID":…}]}`；v2 是 `GET /api/v3/traces?query.service_name=…&query.startTimeMin=…`
  （RFC3339，两个时间都必填）、返回 **OTLP JSON**（`result.resourceSpans[].scopeSpans[].spans[]`，
  tag 变成 `attributes` 数组，键名 snake_case）。`/api/services` 在 v2 是 404，对应 `/api/v3/services`。
  `README-testing-capabilities.md` 里那段按 v1 结构解析的 curl 必须重写，否则换成 v2 后是一条
  静默的空结果。
- **手上那个手工起的 v1 容器要停掉**：`docker rm -f claw4j-jaeger`。它与 compose 起的那一个抢
  16686 / 4318，Boot 拉 compose 时会起不来。手工容器没打 Boot 的 label，不会被自动收掉。
- **local 下没起后端时会有持续导出失败日志**（每 5 秒一批），两路各一份。这是"默认指向本地"的
  必然代价，也是它比"配了但没生效"好的地方：失败在日志里说话。只要用 local profile 就自动起
  Jaeger，实际只有 Langfuse 那一路需要额外 `npx`。
- **Langfuse 不在 compose 里**：`langfuse-lite` 是 npm 包（要 node），自托管 Langfuse 要
  clickhouse + redis + minio 一整套，都不适合塞进这个只起三个容器的 compose。所以 Langfuse 那一路
  是"配好了、后端自己起"，而不是"自动起来"。
- **占位 key 只在本地有意义**：`pk-local-dev` / `secret-local-dev` 连真 Langfuse 必然 401。
- **两处配置要同步**：`application-local.yml.example`（入库、给别人抄）与本地实配各一份，改了模板
  不会自动改本地那份。

## 退场条件

- Jaeger 变成一个必须带配置文件的部署（v2 起别的角色、换持久化存储）——那时 compose 里那条要补
  `--config` 与卷，"零配置"就不成立了，需要重新决定要不要保留默认打开；
- Langfuse 官方给出一个单容器的本地镜像（不再需要 `langfuse-lite` 的 node 环境），把它并进 compose；
- 本地默认导出在真实机器上成为负担（例如日志量不可接受），退回"local 里默认 false、需要时 export"。
