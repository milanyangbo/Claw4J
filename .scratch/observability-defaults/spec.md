Status: open

# 本地默认把 trace 送进 Jaeger v2 与 Langfuse

## Problem Statement

两个远端出口都实现完整，但默认关着，看一条 trace 要记一串启动参数：

- 本机有一个手工起的 `claw4j-jaeger` 容器跑了三天，Jaeger 里也有过 `claw4j` 服务的数据，但每次
  启动都要敲 `--claw4j.observability.enabled=true --claw4j.observability.endpoint=…`，忘了就是空白；
- 结果就是 `docs/acceptance/2026-12-02/rag-rerun/README.md` 里那条缺口——「L8 的 span 属性没在
  Jaeger 里逐条复看」，不是不想看，是要看的时候先得想起来怎么开；
- 文档教的 `jaegertracing/all-in-one:latest` 已经退役（v1 于 2025-12-31 EOL），compsoe 里也没有
  jaeger 这个服务。

## Solution

裁决与代价见 ADR-0064：**默认打开落在 local profile，不落在全局**。Jaeger 由 compose 提供，
local profile 已经开着 `spring.docker.compose.enabled`，所以它随应用自动起来。

| 票 | 事 | 依赖 | 状态 |
| --- | --- | --- | --- |
| 01 | compose 加 jaeger v2；local 模板默认打开两个出口；README 的 L 节按 v2 重写 | — | open |

## 不做什么

- **不改全局默认值**：`application.yml` 里两个 enabled 仍是 false。生产的 collector 地址不可能猜，
  默认指向 localhost 等于给每个部署埋一个连不上的出口。
- **不做 collector 探活**：观测不是业务的前置条件。导不出去时 OTel 自己会持续打日志，是可见的失败；
  把它做成启动前置条件，等于让观测后端挂掉时业务也起不来。
- **不把 Langfuse 塞进 compose**：`langfuse-lite` 是 npm 包（要 node），自托管要 clickhouse + redis
  + minio 一整套。它停在"配好了、要自己起后端"。
- **不顺手开 logs 出口**：实测 v2 的 `/v1/logs` 仍是 404，`logs-endpoint` 继续留空。
