# ADR-0067：默认全开——能力默认在，缺依赖就起不来

**日期**：2026-12-02
**状态**：accepted

## 背景

ADR-0066 把默认值往"能用的一侧"收了一步，但留了七项**仍默认关**，理由是"它们要么要外部依赖，
要么有合规/安全含义"。用户裁决（2026-12-02）：这七项全部打开，不再默认关。

裁决的逻辑与 AGENTS.md 一致，只是把它推到底：**默认关掉的能力，只会在出事后被人打开**；
一个部署"少了知识库 / 少了沙箱 / 少了审计留痕"，从外面看与"配好了"没有区别。所以默认应当
是"能力在"，而"依赖不在"这件事必须表现为**起不来**，不是**安静地少一块**。

## 裁决

七项全部改默认值，每一项都写清"打开之后依赖什么"：

| 键 | 新的默认 | 打开之后依赖什么 | 缺了会怎样 |
| --- | --- | --- | --- |
| `claw4j.observability.enabled` | `true` | `endpoint`，默认给 `http://localhost:4318` | 起得来，但每 5 秒一批导出失败日志 |
| `claw4j.observability.langfuse.enabled` | `true` | 两个 key（凭据，不进仓库） | 起得来，打一条点名 WARN，不建出口 |
| `claw4j.prompt-archive.enabled` | `true` | 库表 `claw4j_run.prompt_archive` | 起不来（ADR-0066 票 03 的探表管住） |
| `claw4j.rag.enabled` | `true` | 文档目录，默认 `examples/knowledge` | 起不来（缺目录 / 目录空即失败，本来就是这设计） |
| `claw4j.tools.files.write-enabled` | `true` | 工作目录写权限 | 起得来，模型能改工作区 |
| `claw4j.tools.elevated.enabled` | `true` | `allow-from`，默认 `["*"]` | 起得来；提权只在本段对话内有效，`ttl: 30m` 到点回 off |
| `claw4j.tools.sandbox.mode` | `all` | 本机 Docker + `mode` 对应的镜像（默认 `alpine:3`） | 起不来（探不通 Docker、镜像拉不到都失败，不回落宿主） |

**两个连带改动，不写清就等于没做：**

1. **`elevated.allow-from` 的 `"*"` 现在不生效。** `ElevatedProperties#allows` 是精确匹配
   （`allowFrom.contains(userId)`），写 `"*"` 只会允许一个名字真叫 `*` 的用户。要让上面那行
   真的"谁都能提权"，必须让 `*` 成为**显式通配**——与 `claw4j.channel.*.users` 里 `"*"` 的语义
   对齐（那里已经写明「`["*"]` 是显式写下的谁都行」）。
2. **`observability.endpoint` 的默认值。** ADR-0064 的裁决是「生产不猜 collector 地址，全局默认关」。
   这一条现在被推翻：全局默认指向 `http://localhost:4318`。**这是明确的退让**——本机排障零配置，
   代价是不在同机跑 collector 的部署会持续刷导出失败日志。

## 代价

- **「`java -jar` 一把就跑」从此不成立。** 默认配置现在同时要求：库（含表）、文档目录、Docker。
  少任何一样都是启动失败。这正是这一轮要的效果，但 README 里"不装数据库也能启动"那类句子必须
  改成"关掉哪几项才能无依赖启动"。
- **测试面会先红一批。** `@SpringBootTest` 里凡是没有显式关掉 rag / sandbox / persistence 的用例，
  现在会去连库、建索引、探 Docker。处置：测试侧统一显式关掉（那几项在测试里没有意义），
  不许用"改回默认关"来换绿。
- **沙箱的每一条命令都进容器**：比宿主慢一截，且 `alpine:3` 里没有常见工具链，靠
  `CLAW4J_SANDBOX_IMAGE` 换镜像。默认值取 `alpine:3` 是现状，本票不换。
- **默认镜像在国内网络下可能压根拉不到**：实测本机 `docker.io/library/alpine:3` 拉取超时，
  于是「默认 all」在装不上这个镜像的机器上会让应用起不来。部署必须把
  `CLAW4J_SANDBOX_IMAGE` 指到一个能拉的镜像站（与 compose 里 postgres / redis 的做法一致）。
  这条不是缺陷，是「默认开 = 依赖必须满足」的直接后果。
- **存档默认开意味着业务正文默认落库**：ADR-0063 裁决 3 说「要不要存由部署按合规说」，现在改成
  "默认存，不合规的部署显式关"。这是把选择权从"默认不存"挪到"默认存"，方向反了，须在
  README 的合规段落写明。
- **`allow-from: ["*"]` 等于默认谁都能提权**：`/elevated full` 会让这一段对话跳过审批。
  提权是会话级、`ttl` 到期自动回 off，但它确实是这一轮里风险最高的一项。

## 退场条件

- 出现"必须先能起来、之后再补依赖"的部署形态（例如 K8s 里迁移在 initContainer）→ 把探表与
  探 Docker 改成"等一次再判"，而不是把默认值调回关。
- 默认全开在真实部署上造成持续的导出失败噪音（没 collector 的机器）→ 重新评估
  `observability.endpoint` 是否该留空，并回到 ADR-0064 的裁决。
- 有人因为 `allow-from: ["*"]` 误开提权 → 收回通配语义，改成必须逐个列名。
