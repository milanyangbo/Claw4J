# ADR-0064：本地默认把 trace 送进 Jaeger 与 Langfuse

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

1. **`compose.yaml` 加 jaeger，镜像 pin 在 v1 的 `1.76.0`，不换 v2。** 写法照 postgres / redis：
   `${CLAW4J_JAEGER_IMAGE:-jaegertracing/all-in-one:1.76.0}`。
   选 v1 不是不知道它 EOL，是**换 v2 在这个场景下不划算**：本机那个跑了三天的容器 digest 就是
   `1.76.0`（`sha256:ab6f1a1f0fb4…`，与本地 `latest` 同一个镜像）——换 v2 等于把一套正在用的后端
   连同它的查询接口一起换掉，而 `README-testing-capabilities.md` 里那段按 `/api/traces` 解析的脚本
   是验收依据（v2 是 `/api/v3/traces`、参数改 `query.*`、返回 OTLP JSON，那段必须重写）。
   v2 的收益只有"当前线、有安全补丁"，而这个容器只绑本机端口、不承载别人的流量。
   实测（v1.76.0）：UI 200、`POST /v1/traces` 200、`POST /v1/logs` 404——yml 里那句
   「Jaeger 的 `/v1/logs` 是 404」继续成立，不用动。
2. **后端进 compose，起法收敛到一条 `docker compose up -d`。** local profile 已经开着
   `spring.docker.compose.enabled: true` 且 `lifecycle-management: start-and-stop`，Boot 会管
   compose 里的容器、退出时收掉。**但它不会为"新加进 compose 的服务"补拉容器**——实测：本机
   postgres / redis 已在跑的情况下起应用，`docker compose ps -a` 里连 jaeger 的 created 状态都没有，
   应用往 4318 一路 `Connection refused`，手动 `docker compose up -d jaeger` 之后才通。
   所以「默认打开」的完整含义是：**`docker compose up -d` 一次 + `--spring.profiles.active=local`**，
   启动参数一个不用加。原先以为加进 compose 就够，实测不成立，这一条按实测写。
3. **local profile 写明两个出口**（`application-local.yml.example` 与本地实配各一份）：
   `observability.enabled: true` + `endpoint: http://localhost:4318`；
   `langfuse.enabled: true` + `endpoint: http://localhost:3000`。
   **两个 key 只从环境变量来**（`${LANGFUSE_PUBLIC_KEY:}` / `${LANGFUSE_SECRET_KEY:}`，写进 `.env`，
   `.env.example` 给空键加注释）：凭据不进库，也不该在配置模板里留一个看着像真的占位串。
   `langfuse-lite` 不校验 key、随便填能通；不填则这一路不导并在启动时点名缺哪一项——这是可见的
   "缺凭据"，不是静默跳过。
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

- **明知 EOL 仍用 v1。** v1 于 2025-12-31 停维护，`all-in-one` 在 Docker Hub 已标 deprecated，
  不再有安全补丁。这一条是明确接受的代价：它只绑本机两个端口、只收本机应用发来的 trace。
  一旦要让 Jaeger 对外可见（局域网共享、给别人看、承载非本机流量），这个前提就没了——见退场条件。
- **手上那个手工起的 v1 容器要停掉**：`docker rm -f claw4j-jaeger`。它与 compose 起的那一个抢
  16686 / 4318，Boot 拉 compose 时会起不来。手工容器没打 Boot 的 label，不会被自动收掉。
  停掉不丢东西：它的镜像就是 `1.76.0`（digest 一致），compose 起来的是同一个。
- **local 下没起后端时会有持续导出失败日志**（每 5 秒一批），两路各一份。这是"默认指向本地"的
  必然代价，也是它比"配了但没生效"好的地方：失败在日志里说话。`docker compose up -d` 之后
  Jaeger 那一路就通了，实际只有 Langfuse 那一路需要额外 `npx`。
- **Langfuse 不进 compose，因为它没有 docker 镜像。** `langfuse-lite` 是 Langfuse 官方的单进程
  实现（`langfuse/langfuse-lite`）：一个进程、一个 SQLite 文件、零运行时依赖，只发布到 npm 与
  PyPI，README 开头写的就是 "No Docker, no account, no databases to run"。要它进 compose 只剩两条
  路，都比现在差：用 `node:22-alpine` 自己包一层（得加 `--host 0.0.0.0`、挂 npm 缓存卷，等于
  自己维护一个镜像），或者上官方自托管那 7 个服务（web / worker / AI Gateway / ClickHouse /
  MinIO / Redis / Postgres，约 980 MB 镜像，本地试用按 2 核 8 GiB 起，要生成 7 个密钥，而且
  MinIO 占 9090 与应用的管理端口直接冲突）。所以它停在"配好了、起一条 `npx`"，用法在 README 的 L11。
- **Langfuse 这一端是 beta。** `langfuse-lite` 自述 "beta, an experiment"，仓库 2026-11-20 建、
  3 stars，能力只覆盖 tracing / scores / datasets / experiments（没有 prompt 管理、评估器、看板、
  指标 API），且不校验 key——谁连上端口谁就能读写全部数据，所以它只听 `127.0.0.1`。
  当"本地看 data 的窗口"够用，当"团队共享的 Langfuse"不行：那个要换 Cloud 或自托管，
  数据用 `langfuse-lite push` 迁过去。
- **Langfuse 的 key 要在 `.env` 里自己填**：不填时这一路不导、启动时一条点名 WARN。想立刻收到就
  `npx -y langfuse-lite serve` 并把两个 key 随便填上。
- **两处配置要同步**：`application-local.yml.example`（入库、给别人抄）与本地实配各一份，改了模板
  不会自动改本地那份。

## 退场条件

- **Jaeger 需要对外可见**（局域网共享、给别人看、承载非本机流量）：那时"只绑本机"这个前提消失，
  EOL 镜像不再可接受，换 v2（`jaegertracing/jaeger:2.23.0`：OTLP 端口不变、`/v1/traces` 实测 200，
  但查询 API 是 `/api/v3/*`、参数 `query.*`、返回 OTLP JSON，README 那段脚本要一起改）；
- Jaeger 变成一个必须带配置文件的部署（换持久化存储、起别的角色）——那时 compose 里那条要补
  `--config` 与卷，"零配置"就不成立了，需要重新决定要不要保留默认打开；
- Langfuse 官方给出一个单容器的本地镜像（不再需要 `langfuse-lite` 的 node 环境），把它并进 compose；
- 本地默认导出在真实机器上成为负担（例如日志量不可接受），退回"local 里默认 false、需要时 export"。
