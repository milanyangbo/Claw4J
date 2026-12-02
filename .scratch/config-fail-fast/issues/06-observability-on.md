# 06: 观测两个开关默认开

**What to build:** `claw4j.observability.enabled` 与 `claw4j.observability.langfuse.enabled` 默认 `true`；
`endpoint` 默认 `http://localhost:4318`（原来留空）。不带任何参数起实例就往 Jaeger 送 trace。

**裁决：** [ADR-0067](../../../docs/adr/0067-defaults-all-on.md)（覆盖 ADR-0064 里"全局默认关、
不猜 collector 地址"那半条）

**Blocked by:** —

**Status:** resolved

## 做什么

1. `application.yml`：`enabled: ${CLAW4J_OBSERVABILITY_ENABLED:true}`、
   `endpoint: ${OTLP_ENDPOINT:http://localhost:4318}`、
   `langfuse.enabled: ${LANGFUSE_ENABLED:true}`。
2. 注释按新事实重写，写清两件事：没起 Jaeger 时是**持续导出失败日志**（每 5 秒一批），
   而 Langfuse 没 key 时只打一条点名 WARN、不建出口。
3. `application-local.yml.example` 与本地实配里那几行**删掉**（已经是默认值，留着只制造"两份真相"）。
4. `README-testing-capabilities.md` 的 L 节：起后端那一步仍然要 `docker compose up -d`，
   但"local profile 默认打开"这句要改成"默认就开着"。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 默认 profile 绑完 `exporting()` 为真，且指向 4318 | `ConfigDefaultsTest#observabilityExportsByDefault` | 现在 `enabled` 是 false，`exporting()` 为假 | ✅ |
| 默认 profile 绑完 Langfuse 开关为真、但缺 key 仍不导 | `ConfigDefaultsTest#langfuseOnByDefaultButNeedsKeys` | 现在 `enabled` 是 false | ✅ |
| 没给 key 时 `missing()` 点名两项 | 并进上一条（`langfuseOnByDefaultButNeedsKeys` 里就有这句断言） | —— | ⏳ |

复核：待跑

## 缺口

- **默认指向 localhost 的导出器会在没 collector 的机器上持续报错**：ADR-0067 明确接受。要静音就
  得显式 `CLAW4J_OBSERVABILITY_ENABLED=false`。
- **Langfuse 的 key 是凭据，不进仓库**：所以"默认打开"只到"开关打开"，真导出仍要 `.env`。
- **`missing()` 点名那一行并进了 `#langfuseOnByDefaultButNeedsKeys`**：同一个方法里既有"缺 key 不导"也有"点名缺哪两项"，拆成两条只是重复。
