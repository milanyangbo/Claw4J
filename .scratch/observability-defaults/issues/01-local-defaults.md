# 01: local profile 默认把 trace 送到 Jaeger 与 Langfuse

**What to build:** 带 `--spring.profiles.active=local` 起应用，Jaeger 由 compose 自动拉起、trace 自动
送进去，不需要再敲 `--claw4j.observability.enabled` 这类参数；Langfuse 那一路同样默认指向本地
`http://localhost:3000`，用不校验 key 的 `langfuse-lite` 就能收到。Jaeger 镜像固定成 v1 的
`1.76.0`（与手上那个容器的 digest 同一个），不换 v2。

**裁决：** [ADR-0064](../../../docs/adr/0064-local-trace-export-defaults.md)

**Blocked by:** —

**Status:** resolved

## 做什么

1. **`compose.yaml` 加 jaeger**，照现有两个服务的写法：
   ```yaml
   jaeger:
     image: ${CLAW4J_JAEGER_IMAGE:-jaegertracing/all-in-one:1.76.0}
     container_name: claw4j-jaeger
     ports:
       - "16686:16686"   # UI
       - "4318:4318"     # OTLP HTTP
   ```
   - **pin 到 `1.76.0`，不用 `latest`**：手上那个容器跑的就是这个 digest（`sha256:ab6f1a1f0fb4…`），
     固定它不改变任何现有行为，只是别让 `latest` 哪天变了自己不知道。
   - **不加 healthcheck、不给应用加 `depends_on`**：观测不是业务的前置条件（ADR-0064 里那段
     「为什么不做启动探活」）。
   - 文件头注释里补一行镜像站覆盖的用法（`CLAW4J_JAEGER_IMAGE=docker.m.daocloud.io/...`），
     与 postgres / redis 一致；本地 `.env` 里就写这一行。

2. **`application-local.yml.example`（入库模板）加 observability 段**：
   ```yaml
   claw4j:
     observability:
       enabled: true
       endpoint: http://localhost:4318
       langfuse:
         enabled: true
         endpoint: http://localhost:3000
         public-key: ${LANGFUSE_PUBLIC_KEY:}
         secret-key: ${LANGFUSE_SECRET_KEY:}
   ```
   **key 只从环境变量来，模板里不给默认值**：凭据不进库，也不该在配置模板里留一个"看着像真的"
   占位串。注释要说两件事：① 这两条出口分别去哪儿；② 两个 key 填在 `.env` 里，`langfuse-lite`
   不校验、随便填能通，连自托管或云端要换真的，不填则这一路不导并在启动时点名 WARN。

3. **`.env.example`（入库）加两个空键**：
   ```bash
   # Langfuse 出口的凭据。langfuse-lite（npx -y langfuse-lite serve）不校验，随便填能通；
   # 自托管或云端要换真的，否则 401。不填就不导这一路，启动日志里会点名缺哪一项。
   LANGFUSE_PUBLIC_KEY=
   LANGFUSE_SECRET_KEY=
   ```
   本地 `.env`（不入库）填上实际值。

4. **本地实配 `application-local.yml` 同步加同一段**（该文件不入库，所以模板改了本地不会跟着变）。

5. **`application.yml` 不动**：`${CLAW4J_OBSERVABILITY_ENABLED:false}` 与
   `${LANGFUSE_ENABLED:false}` 保持默认关。生产不猜 collector 地址（ADR-0064 第 4 条）。

6. **`README-testing-capabilities.md` 的 L 节改两处**（按「README 只写现状」的规矩，不写票号与理由）：
   - 起后端那段 `docker run …/jaegertracing/all-in-one:latest` → `docker compose up -d`（已含
     jaeger）；写明 Boot **不会**为后来加进 compose 的服务补拉容器（实测），所以 `docker compose
     up -d` 这一步不能省；顺带说明手上若有一个手起的 `claw4j-jaeger` 要先 `docker rm -f` 掉，
     否则与 compose 那个抢端口；
   - 「实例命令末尾追加两行」那两行删掉，改成一句「local profile 已默认打开」。
   - **查 trace 那段 curl 与解析脚本不动**：仍是 v1 的 `/api/traces?service=…`，因为镜像没换版本。

7. **迁移动作**：`docker rm -f claw4j-jaeger` 收掉手起那个，交给 compose 管。这一步的操作说明进
   README 的 L 节，不进 ADR（ADR 是决策，README 是操作）。

## TDD 用例清单

**扩在已有的 `ObservabilityConfigBindingTest` 里，不新建类**：它已经在做同一件事（读仓库里真的
`application.yml` 绑到 `ObservabilityProperties`），再开一个类等于两处维护同一个判据。加一个
读 `application-local.yml.example` 的 loader 就够。

这一组测的是**配置契约**（yml 绑上来判成什么），不是行为——配置写错的症状是「看着打开了、
其实没导」，只有绑定期能抓住。

文件路径注意：compose.yaml 在仓库根，surefire 的工作目录是模块目录，所以是 `../compose.yaml`。

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 默认 profile 绑完就往 4318 导（原为「local 模板往外导」） | `ConfigDefaultsTest#observabilityExportsByDefault` | 当时 `enabled` 是 false，`exporting()` 为假 | ✅ |
| ~~默认 profile 不往外导~~ 已被 ADR-0067 反过来 | `ObservabilityConfigBindingTest#defaultProfileExportsToLocalCollector` | —— | ⏳ |
| Langfuse 开关开、没 key 不导且点名两项；补上 key 才导 | `ConfigDefaultsTest#langfuseOnByDefaultButNeedsKeys` / `ObservabilityConfigBindingTest#langfuseExportsOnceKeysAreGiven` | 当时没有段：`enabled()` 是 false，`missing()` 说缺 `enabled` 而不是缺 key | ✅ |
| compose 里的 jaeger pin 在 `1.76.0`，不带 `latest` | `ObservabilityConfigBindingTest#composePinsJaegerWithoutLatest` | compose 里没有 jaeger 服务 | ✅ |

复核：2026-12-02 `./scripts/verify.sh` 全绿（失败 0 / 错误 0 / 跳过 0）。

> 第三条在实施时红过一次，是个真问题：`verify.sh` 会载入 `.env`，而新的 key 就在里面，
> `StandardEnvironment` 默认带的 `systemEnvironment` 把 `${LANGFUSE_PUBLIC_KEY:}` 解析成了真值，
> 于是「没 key 就不导」那条断言在有 key 的 shell 里失败、在我单独跑的时候绿。
> 修法是把 `systemEnvironment` 从测试的 Environment 里摘掉——这几个测试验的是「yml 绑成什么」，
> 不该受 shell 影响。

## 实机验收（不勾进上表）

这些验的是"真的到了后端"，不是"配置绑对了"：

1. `docker rm -f claw4j-jaeger`（收掉手起的）→ `--spring.profiles.active=local` 起应用 →
   `docker ps` 里出现 `claw4j-jaeger`，镜像是 `all-in-one:1.76.0`，且是 Boot 拉起来的
   （带 `com.docker.compose.*` label）。
2. 提一句知识型问题 → 等 8 秒 → **现有那段 curl 不动**，返回非空 `data` 且里面有
   `claw4j.execution.id`（它同时是"没换版本"的验证：换成 v2 这条路就不通了）。
3. `npx -y langfuse-lite serve` 起着时，同样一轮能在 `localhost:3000` 里看到同一条 trace；
   **没起时不打 401、也不静默**，是一条点名的导出失败日志——这一条要对照着看，确认失败是可见的。
4. `./scripts/verify.sh` 全绿。

现场材料放 `docs/acceptance/2026-12-02/jaeger-local/`（不入库，与其它现场一致）。

## 缺口

- **「默认 profile 不往外导」那条守被 ADR-0067 翻掉了**（2026-12-02）：那份 ADR 把
  `claw4j.observability.enabled` 的全局默认改成 true、`endpoint` 默认 `http://localhost:4318`。
  本票当初的裁决是「本地开、全局不猜 collector 地址」，现在全局也猜了——代价是没 collector 的
  机器会持续刷导出失败日志。用例改成 `ObservabilityConfigBindingTest#defaultProfileExportsToLocalCollector`，
  判据的方向反了，不是回归。
- **`logs-endpoint` 继续留空**：实测 Jaeger 的 `/v1/logs` 是 404，本票不碰，等真要用事件时再看。
- **Langfuse 不进 compose**：`langfuse-lite` 是官方单进程实现（一个进程 + 一个 SQLite 文件，
  零运行时依赖），只发 npm / PyPI，README 明写 "No Docker"，没有镜像可写进 compose；
  官方自托管那套是 7 个容器、约 980 MB、本地试用 2 核 8 GiB。它还有 beta 属性（2026-11-20 建、
  3 stars、能力只到 tracing / scores / datasets / experiments）。所以 Langfuse 是"配好了、
  起一条 npx"，与 Jaeger 的"compose 起来"不一样，这个不对称是 ADR-0064 明确接受的代价，
  用法写在 README 的 L11。
- **`application-local.yml` 不入库**：改模板不会改本地那份，两边要手动同步。这条不改（那个文件里
  有真实的人与 key）。
- **镜像停在 EOL 的 v1.76.0**：ADR-0064 接受的代价，退场条件是"Jaeger 需要对外可见"。
