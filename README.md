# Claw4J

![License: MIT](https://img.shields.io/badge/License-MIT-green.svg)
![JDK](https://img.shields.io/badge/JDK-21-blue.svg)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.1.2-brightgreen.svg)
![Spring AI](https://img.shields.io/badge/Spring%20AI-2.1.0-brightgreen.svg)

跑在 Spring AI 2.x 上的企业 Agent 骨架：把模型、IM 和内部系统接成一条能上生产的链路——对话收进来、能力接上去、工具清单卡在模型之前、每一步留下能查的痕迹。业务能力都是插件，仓库自带的销售工具只是示例。

![Claw4J 分层架构](docs/diagrams/architecture.svg)

一次请求从上往下走七步：

1. **通道收下**：HTTP+SSE、飞书、企业微信、钉钉、Slack 各自把平台事件转成同一条入站消息。
2. **接入内核**：认人、按 `event_id` 去重、认领（租约 5 分钟）、按车道排队（最多 60 秒）。同一条事件重推不会变成两条回答。
3. **交给 `AgentPort`**：通道与编排之间只有这一个接口，换通道不碰 agent，反之亦然。
4. **编排跑一轮**：Advisor 链从外到内，见下一节。
5. **选模型**：按候选链挑一个，失败按类型决定换不换。
6. **调工具或查知识库**：都发生在工具循环里；要人批的命令在这里停下等人。
7. **回程**：回答沿原路发回通道，会话、审计、span 各落一份。

左边那两条不是层，是横切：写库与调模型都要经过治理和观测。

## 一轮里发生了什么

九个 advisor 从外到内，顺序只有一份（`AdvisorOrder`），要改就改这一处。图里画的是主线那七个；记忆整理带外跑，会话记忆在工具循环里：

| 序 | advisor | 做什么 | 挪了会怎样 |
| --- | --- | --- | --- |
| 1 | 拦截 | 命中就整轮拒答，连 token 都不花 | 排到记忆里层，历史里出现过一次的词会让这段对话再也问不动 |
| 2 | 轮边界 | 开始前补没答完的工具调用，结束后判一次压缩 | 放进工具循环里，这两件事会被做很多次 |
| 3 | 拼系统提示词 | 人设 + 口径 + 当前时间 | 排到缓存后面，哈希的是没拼完的提示词，权限隔离与过期判定同时失效 |
| 4 | 长期记忆 | 把这个人那几份 Markdown 注进来 | — |
| 5 | 记忆整理 | 带外跑，本轮不改任何东西 | — |
| 6 | 出站脱敏 | 整通对话只做一次 | 放进循环里，每轮都做一次 |
| 7 | 语义缓存 | 键是整份系统提示词的 SHA-256 | 排在拼提示词之前，等于没带权限 |
| 8 | 工具循环 | 模型要工具就再走一遍链上后面的部分 | — |
| 9 | 会话记忆 | 每轮各落一次：用户消息、工具调用、工具结果、回答 | 挪出循环，工具调用有、结果无，下一轮模型看不到自己刚才拿到了什么 |

三处位置的代价值得记住：

- **拦截必须在最外。** 命中时框架直接返回一句固定答复，这一轮连会话都不进；排到记忆里层的话，只要历史里有过某个词，之后每轮都被它拦下，用户看到的是"从某句话开始怎么问都不理我"。
- **缓存必须在拼提示词之后。** 缓存键是系统提示词的哈希，权限指纹与日期都在里面；这两个少一个，guest 和 admin 问同一句话会互相命中。阈值 0.93，取"宁漏不误"：漏了只是没省到钱，误了会答错。
- **会话记忆必须在工具循环里。** 它落的是"模型这一轮实际看到的东西"，所以写进库的必须就是发出去的：不能入库前打码、不能截断，否则框架认不出"库里最后 k 条 = 本次请求的前 k 条"，整段历史会被重复拼进提示词。要改内容只能在源头改——工具结果在出口抹凭据，回答在出站时脱敏。

## 能力

### 五条通道，一份逻辑

HTTP+SSE、飞书长连接、企业微信、钉钉、Slack 各自适配，但只做"收进来 → 认出是谁 → 发出去"。去重、认人、异步、回推在 `core.channel.kernel` 里只有一份，加一条通道不用重写这些。

通道凭据两两成对：飞书要 `APP_ID` + `SECRET`，企业微信要五个变量齐，钉钉的 `client-secret` 同时是验签密钥。少一个就不装配，不是半开着。

### 工具：四种来源，一个形状

Java `@Tool`、MCP server（stdio 或 HTTP）、Skill、子 Agent——对模型都是"工具名 + 参数 Schema"，编排层不出现"这是哪一层"的分支。

模型能看见哪些由配置决定：先按画像（`minimal` / `messaging` / `coding` / `full`）框一层，再叠 `allow`（只能收窄）、`alsoAllow`（能放宽）、`deny`（最后生效）。**看不见的工具不在清单里**，模型不会先计划再撞墙，也不会说"我没有权限"——它根本不知道有这个东西。

默认六个常驻（`Read` / `Grep` / `Glob` / `AskUserQuestionTool` / `TodoWrite` / `schedule_task`）加一个 `toolSearchTool`，其余要搜一次才拿得到。工具不超过 10 个时全塞，超过才换成渐进式披露；检索默认 hybrid（关键字 ∪ 向量按名次融合，读的是中文译文），不想带向量库就换 lucene。这一层是确定性指标：88 道题、58 个工具上 R@5 = 0.852（关键字与向量各半），绝对门 0.80。

要人批的两类互相独立：命令（`exec.mode` 的 `security` 与 `ask` 两段，默认未命中白名单就问人），以及 `approval.required-tools` 点名的工具。批准按"工具名 + 参数指纹"兑现，模型改一个字就要重批。

还有一道熔断：合计 150 次、单工具 40 次，到点抛异常把当前回答直接交回。不能把"超限"当工具结果喂回去——模型会再试一次，上限等于没设。

### 知识库：每段带出处

一个目录进来，切块按句子边界，只有长到 800 token 才硬切——按字数切会把"押金逾期按日万分之五计息"劈成两半。

一次提问：向量与 BM25 各召回 25 条，合并去重，重排到 20 条，最后给模型 10 段。每段前面标「文档标题 › 章节路径」，回答里的引用因此追得到原文；同一种说法散在三份文档里时，几段的向量几乎一样，这一行也是唯一能分清谁是谁的东西。

开了知识库就必须配目录，否则启动失败；索引重建期间请求等闸门，超时回 503，不拿旧索引去答。

### 记忆：一段对话，和一个人

两套东西寿命不同，混着看就会以为是"它忘事"。

- **会话记忆**按「人 + 通道 + 对话」落库，是整条消息的流水。窗口 65536 token，用到一半（约 32k）就压，保留最近 20 条；压缩留结论、丢细节，所以"按签约主体算、不按开票主体"这类约定往往进不了摘要。压不成不影响这一轮：只记一次失败计数，照常回答。
- **长期记忆**是磁盘上每人一个目录的 Markdown，模型自己挑事实写进去。`MEMORY.md` 每轮都进上下文，超过 200 行截断。
- 被压掉的原话还能按字面翻回来（`recall_session`），一次最多 5 条、按关键词匹配；换个说法就找不到，这是它的边界。

`recall_session` 的可见范围默认是 `all`，也就是能翻到别人的会话。多用户部署必须改成 `self`。

### 可观测：一轮一个 trace

一轮是一棵 span 树：`http post /api/chat` → `spring_ai chat_client` → 每个 advisor 一条 → 每调一次模型一组 `chat <模型>` → 每次工具一条 `execute_tool <工具>`。纯问答 13 条，带工具 25–32 条，判据是"那串 advisor 都在、模型与工具在对应位置"。

trace 与日志走 OTLP 的 HTTP 口（4318）。trace 里那份提示词只有头尾、中间省略；要看全文去提示词存档。指标不走 OTLP，走 `/actuator/prometheus`（9090）——"链路能看到、指标看不到"多半是查错了端口。

起来之后看这几个地址：

| 地址 | 是什么 | 什么时候打开 |
| --- | --- | --- |
| `http://localhost:16686` | jaeger 界面（compose 里的 `claw4j-jaeger`，all-in-one） | 把日志里那个 `traceId` 粘进搜索框，看这一轮的 span 树 |
| `http://localhost:4318` | OTLP 的 HTTP 入口，应用往这儿发，不是给人看的 | 只有换成真 collector 时才要改 |
| `http://localhost:9090/actuator/health` | 健康检查 | 探活 |
| `http://localhost:9090/actuator/prometheus` | 指标，Prometheus 抓这个口 | 接 Prometheus / Grafana |
| `http://localhost:9090/actuator/metrics` | 指标清单，不带时间序列 | 不确定指标叫什么名字时，先在这儿找 |
| `http://localhost:3000` | Langfuse（自托管，或 `npx -y langfuse-lite serve`） | 看模型视角的提示词与回答对照 |

9090 那三个只绑 `127.0.0.1`，同一台机器以外打不开；16686 和 4318 是 compose 映射出来的，默认对所有网卡开放。

**启动后一直刷导出失败，八成是 Langfuse。** 两个远端出口默认都开着：通用 OTLP 指 `localhost:4318`（compose 里的 jaeger，带 `local` profile 会一起拉起，通常起得来），Langfuse 指 `localhost:3000`。只要 `.env` 里填了 `LANGFUSE_PUBLIC_KEY` 与 `LANGFUSE_SECRET_KEY`，这条出口就会建——而很少有人本地跑着 Langfuse，于是每导一批就少一个连接，日志一路刷。请求不受影响，只是吵。

三种处置，按要不要看 trace 选：

- **想看**：`npx -y langfuse-lite serve`，它不校验 key，页面就在 3000。
- **不想看、只留本机排障**：把这条关掉。注意 `local` profile 在 `application-local.yml` 里把 `enabled: true` 写死了，**`LANGFUSE_ENABLED` 盖不住它**——那个变量名的前缀是 `langfuse.enabled`，没到 `claw4j.observability` 这一层，而文件里的值又比 base 配置优先，占位符根本没机会展开。要么命令行 `--claw4j.observability.langfuse.enabled=false`，要么直接改 profile 文件。
- **连 jaeger 都不想发**：再加上 `--claw4j.observability.endpoint=`（同样是命令行，别指望 `OTLP_ENDPOINT` 盖掉 profile），通用那条也不建。控制台那份想省日志再关 `CLAW4J_OBSERVABILITY_CONSOLE_SPANS=false`——本机排障最有用的是它，关之前想清楚。

三个出口全关、`enabled` 还是 true 时，启动会留一条 WARN 说"观测已开但没有配出口"：不是错，只是提醒你现在没有任何 span 会出去。`OTLP_LOGS_ENDPOINT` 默认空，本来就不发 OTel 事件，不用管。

## 快速开始

前置：**JDK 21**、**Docker**（数据库）、**python3**（示例 MCP server）、一个 `DEEPSEEK_API_KEY`。

```bash
git clone git@github.com:milanyangbo/Claw4J.git && cd Claw4J
echo 'DEEPSEEK_API_KEY=sk-xxxxxxxx' > .env

# 本地配置模板：可能放真实 key 与真实的人，所以只在本地存在
cp claw4j-app/src/main/resources/application-local.yml.example \
   claw4j-app/src/main/resources/application-local.yml

./mvnw -q -DskipTests package
java -jar claw4j-app/target/claw4j-app-0.1.0-SNAPSHOT.jar --spring.profiles.active=local
```

**起之前把用户名填进 `claw4j.channel.http.users`。** 模板里是空列表，空的意思是**谁都不能进**——不填这一步，第一次请求就是 401。

`local` profile 按 `compose.yaml` 拉起 Postgres(pgvector) 与 Redis Stack，退出时回收；compose 文件在仓库根，所以要在根目录启动。

起来就问（`X-Claw4j-User` 必填且必须在上面那份名单里；`X-Claw4j-Chat-Id` 可选，缺省回落到用户名）：

```bash
curl -s -X POST http://localhost:8080/api/chat \
  -H 'Content-Type: application/json' -H 'X-Claw4j-User: ethan' \
  -d '{"text":"这个进程现在堆内存上限是多少？线程数呢？"}'
# {"chatId":"http:ethan","text":"堆内存：已用 … / 上限 …；处理器 … 核；线程数 …；已运行 … 秒"}
```

第一次跑最容易卡在三处：**401** 是这个人不在名单里（不是 key 错了）；**Redis 必须是 Stack**（带 RediSearch，普通 `redis` 建不出向量索引，语义缓存启动即失败）；**没有 key 应用起不来**，不降级。

健康检查在另一个端口：`curl -s localhost:9090/actuator/health`。国内拉不到官方镜像，在 `.env` 里设 `CLAW4J_POSTGRES_IMAGE` / `CLAW4J_REDIS_IMAGE` 换镜像站。起不来、或者跑起来之后行为不对，先翻 [README-QA.md](README-QA.md) 开头那张「按症状翻」的表。

不想先配 key 也能看到网页界面：`python3 examples/demo/demo_page_mock.py`，然后开 `localhost:8099/demo/index.html?chat=web-1`。截出来的三张在 [演示](README-demonstration.md) 末尾。

## 接口与权限

### HTTP 接口

| 接口 | 方法 | 说明 |
| --- | --- | --- |
| `/api/chat` | POST | 同步问答：连接挂起直到答完，返回 `{"chatId":"...","text":"..."}` |
| `/api/chat/stream` | POST | 同步 + SSE，事件 `chunk` / `done` |
| `/api/chat/send` | POST | 异步提交一轮，立刻回 202；这个会话已有轮在跑是 409，线程池满是 503 |
| `/api/chat/events` | GET | SSE 看这一轮的过程与结果（页面走这条） |
| `/api/chat/abort` | POST | 取消这一轮，204；没有活动轮是 404 |
| `/api/chat/questions` | GET | 有没有在等答复的问题 |
| `/api/chat/answer` | POST | 回答那个问题：204 收下；422 格式拆不开；409 没人在等 |
| `/api/approvals` | GET | 列出待批 |
| `/api/approvals/{id}` | GET / POST | 读一条现在的样子 / 批或拒 |

请求体 `{"text":"..."}`，可带 `notifyPolicy`（`done_only` 默认 / `silent` / `state_changes`，拼错是 400）。请求头 `X-Claw4j-User`（必填）、`X-Claw4j-Chat-Id`（可选）。错误码：`401` 认不出人、`400` 请求体不合法、`409` 这个会话已有一轮在跑、`503` 流式线程池已满；审批那两个接口另有 `403` 没资格批、`404` 编号不存在、`409` 这个按钮已不作数（过期、已被批过、不接受长期放行）。

```bash
# 流式：客户端断开即中断背后的模型调用
curl -N -X POST http://localhost:8080/api/chat/stream \
  -H 'Content-Type: application/json' -H 'X-Claw4j-User: ethan' \
  -d '{"text":"2026-11-16 到 2026-11-22 华东的成交额是多少"}'
# event:chunk / data:该区间华东成交额是 128,400.00…… / event:done
```

### 四层准入

**没有角色请求头**——进来之后能做什么，全由配置决定。

**① 谁能进来。** 认证在网关，这里只认 `X-Claw4j-User`，并要求它在通道白名单里（`claw4j.channel.http.users`，每个 IM 通道各一份）。空 = 谁都不能进，`["*"]` = 不设准入。

**② 他能看见哪些工具。** 画像加三张名单，见上一节。收窄与放宽是两件事，`deny` 最后生效；还可以按模型（`byProvider`）与发送者（`toolsBySender`）继续往下减。

**③ 哪些要人批。** 命令与其它工具两类，互相独立。`exec.mode` 是预设，`security` 与 `ask` 是它的两段：默认 `ask`，白名单命中就跑、未命中问人；`ask: always` 每条都问；`full` 不判白名单也不批。白名单 `exec.allow` 按整条命令前缀匹配；批过"以后都放行"的进库，按命令段匹配。

**④ 谁能批。** `approval.approvers`：空 = 没人能批，请求一路挂到过期；自己提的不能自己批；有效期默认 10 分钟，过期不补点。入口有两个——通道里的卡片，或 `POST /api/approvals/{id}`，两者走同一套资格判定。批了之后在**发起人那段对话**里接着做。"以后都放行"只对那一段命令生效，内联求值（`bash -c "…"`）与 heredoc 不接受持久放行。

## 扩展

加一个能力或一条通道，都是自动配置或一段配置——**不改 Claw4J 的代码，也不在父 POM 里登记**。每一步怎么做、代码长什么样，见 **[`README-adding-capabilities.md`](README-adding-capabilities.md)**。

想先看它**串起来是什么样**（一段对话里七件事：计划、工具、技能、跑命令、审批、问人、记忆）：**[`README-demonstration.md`](README-demonstration.md)**。加完东西要逐条验：**[`README-testing-capabilities.md`](README-testing-capabilities.md)**。

| 你要加的东西 | 写什么 | 例子 |
| --- | --- | --- |
| 一个工具 | `@Tool` 方法 + 自动配置 + `AutoConfiguration.imports` | [1](README-adding-capabilities.md#1-java-工具4-个文件) |
| 一个 MCP server | 一段 YAML，server 用任何语言写，宿主侧不写代码 | [2](README-adding-capabilities.md#2-mcp-server一段-yaml) |
| 技能里的脚本 | 技能目录下的 `scripts/`，`SKILL.md` 写清怎么跑，模型用 `Bash` 跑 | [3](README-adding-capabilities.md#3-技能里的脚本一个目录--skillmd) |
| 一个 Skill | 一个含 `SKILL.md` 的目录，配 `claw4j.skills.directory` | [4](README-adding-capabilities.md#4-skill一份做法) |
| 一个子 Agent | 一份 `*.md`，配 `claw4j.subagents.directory` | [5](README-adding-capabilities.md#5-子-agent一份-md) |
| 一个人设 | 一份 `*.md`，配 `claw4j.agent.directory` 与 `claw4j.agent.default` | [6](README-adding-capabilities.md#6-agent人设这个部署是谁) |
| 一份知识库 | 一个 `*.md` / `*.txt` 目录，配 `claw4j.rag.directory` | [7](README-adding-capabilities.md#7-知识库一个目录) |
| 一条通道 | `ChatChannel` 实现 + 自己的端点，不带任何 IM SDK | [8](README-adding-capabilities.md#8-通道收认人发) |
| 工具观测器 | 一个 `ToolCallListener` bean，工具被调时同步收到事件 | [9](README-adding-capabilities.md#9-工具观测器一个-bean) |
| 定时任务 / 事件提醒 | 不用写代码；模型用 `schedule_task` 建，或 `intent` 按关键词提醒 | [10](README-adding-capabilities.md#10-定时任务与事件提醒默认就开) |
| 长期记忆 | 一个目录，配 `claw4j.advisor.memory.directory`（每人一层子目录） | [11](README-adding-capabilities.md#11-长期记忆一个目录) |

两种情况会**启动失败并点名**，不是默认放行：工具没声明档位；插件没在 `META-INF/claw4j-plugin.properties` 里报它要的核心版本。

## 部署

凭据一律走环境变量（仓库根目录的 `.env` 已被忽略）。

| 变量 | 必填 | 说明 |
| --- | --- | --- |
| `DEEPSEEK_API_KEY` | 是 | 主模型 key，缺失即启动失败 |
| `QWEN_API_KEY` | 否 | 备用模型；也是向量凭据（语义缓存与知识库共用） |
| `FEISHU_APP_ID` / `FEISHU_APP_SECRET` | 否 | 两个都配才装配飞书长连接 |
| `WECOM_*`（五个） | 否 | 企业微信自建应用，五个齐了才装配 |
| `DINGTALK_CLIENT_ID` / `DINGTALK_CLIENT_SECRET` / `DINGTALK_ROBOT_CODE` | 否 | 钉钉机器人；client-secret 同时是验签密钥 |
| `SLACK_SIGNING_SECRET` / `SLACK_BOT_TOKEN` | 否 | 前者只验签、后者只发消息，混了就是"回调全被拒"或"收得到发不出" |
| `CLAW4J_TOOLS_PROFILE` | 否 | 工具画像，默认 `messaging`；要跑命令或改文件的部署显式升到 `coding` / `full` |
| `CLAW4J_SESSION_VISIBILITY` | 否 | `recall_session` 能翻到哪些会话，默认 `all`；多用户部署改成 `self` |
| `CLAW4J_RAG_ENABLED` / `CLAW4J_RAG_DIRECTORY` | 否 | 打开知识库；开了就必须配目录，否则启动失败 |
| `CLAW4J_OBSERVABILITY_ENABLED` | 否 | 观测总开关，默认开；关了不只是不导出，日志里连 traceId 都没有 |
| `OTLP_ENDPOINT` | 否 | 通用 trace 出口，默认 `http://localhost:4318`（jaeger）；留空则这条不建。`local` profile 里写死，要覆盖用命令行 |
| `LANGFUSE_ENABLED` / `LANGFUSE_HOST` / `LANGFUSE_PUBLIC_KEY` / `LANGFUSE_SECRET_KEY` | 否 | 第二条 trace 出口；两个 key 齐了才建，缺哪个启动日志点名。`local` profile 也写死了开关，同样得用命令行关 |
| `OTLP_LOGS_ENDPOINT` | 否 | OTel 事件出口，默认空 = 不发（jaeger 的 `/v1/logs` 本来就是 404） |
| `CLAW4J_OBSERVABILITY_CONSOLE_SPANS` / `CLAW4J_OBSERVABILITY_CAPTURE_CONTENT` | 否 | 前者每条 span 打一行控制台（默认开）；后者把提示词与工具入参写进 span，合规要求下关掉 |
| `CLAW4J_CACHE_REDIS_URI` | 否 | 语义缓存地址，默认 `redis://127.0.0.1:6379` |

`claw4j.*` 每个键的默认值与注意事项都写在 `application.yml` 里。最常改的几个：`claw4j.tools.profile`、`claw4j.tools.exec.*`、`claw4j.approval.*`、`claw4j.channel.*.users`、`claw4j.guard.sensitive-words-file`（词表在 `examples/guard/sensitive-words.txt`，一行一个词）、`claw4j.rag.*`，以及四个目录 `claw4j.{skills,subagents}.directory`、`claw4j.agent.directory`、`claw4j.rag.directory`。

**上生产必须改的两处，现在的默认值是给单人本地用的：**

- `claw4j.tools.sessions.visibility` 默认 `all`，能翻到别人的会话；改成 `self`。
- 私聊分段默认 `main`，同一个人的网页私聊与飞书私聊算同一段；多人可及的部署改成 `per-channel-peer`——装配层拿各通道用户名单的并集对照，多个人而这里还是 `main` 就拒绝启动。

存储三件：**Postgres（带 pgvector）** 放会话、审计、审批、提示词存档；**Redis Stack** 放语义缓存（普通 `redis` 不行，要 RediSearch）；**磁盘**放记忆、技能、人设、子 Agent、知识库。迁移默认不自动跑，`V*__*.sql` 要手动执行；启动期只探表在不在，不替你建表。

**多副本会丢掉一样东西**：会话串行是进程内的锁，用完即删，两个副本各持一把，同一段对话就能同时跑两条。要么做会话粘性，要么接受"并发偶发"靠压缩自愈；入站认领、去重、审计、额度、审批都在库里，多副本下是对的。

## 模块

```
claw4j-app
├── claw4j-agent ──┬── claw4j-toolaccess
│                  ├── claw4j-model
│                  ├── claw4j-observability
│                  └── claw4j-governance
├── claw4j-rag
├── claw4j-channel
└── claw4j-example-sales
```

除 `claw4j-eval` 外，上表每个模块都直接依赖 `claw4j-core`（零框架的那一个）。`claw4j-example-mcp-server` 与它们平级，同样只依赖 core。`claw4j-eval` 接在 `agent` / `rag` / `channel` 上，只为跑题集。

| 模块 | 职责 |
| --- | --- |
| `claw4j-core` | 契约（`domain` / `channel` / `chunk`）+ 能力实现（`tool` / `exec` / `mcp` / `skill`）+ 启动环境。唯一零框架的模块，前三包由 ArchUnit 守 |
| `claw4j-toolaccess` | 工具准入：画像、三张名单、检索索引、常驻名单。只依赖 core，不认识 agent |
| `claw4j-model` | 模型目录、路由、失败分类、冷却与探测、用量计量 |
| `claw4j-observability` | span、指标、日志、质量评分的落点。比 toolaccess 多一条边：要认 model 的缓存用量与角色 |
| `claw4j-governance` | 审计流水、审批闸、额度、提示词存档 |
| `claw4j-agent` | ChatClient 装配、Advisor 链、会话与压缩、子 Agent、定时任务、问人。不认识通道，也不认识任何工具类 |
| `claw4j-channel` | 入站出站适配，按平台分包（http / feishu / wecom / dingtalk / slack） |
| `claw4j-rag` | 切块、索引、混合检索、重排、引用 |
| `claw4j-app` | 启动与装配，接线只发生在这里 |
| `claw4j-eval` | 检索与知识库的评测：起整机跑题集，产出分数与基线 |
| `claw4j-example-sales` | 示例插件：一个业务工具 + 四张业务表 + 种子数据 |
| `claw4j-example-mcp-server` | 示例插件：`java -jar` 就能跑的 Java MCP server（Streamable HTTP，`/mcp`） |

## 文档

| 想知道什么 | 看哪份 |
| --- | --- |
| 出问题了、上线前要评估 | [README-QA.md](README-QA.md)：八类问题，按域或按症状翻 |
| 怎么加一个工具、通道、技能、知识库 | [README-adding-capabilities.md](README-adding-capabilities.md) |
| 一段对话里七件事怎么串起来 | [README-demonstration.md](README-demonstration.md) |
| 怎么逐条验证自己的部署 | [README-testing-capabilities.md](README-testing-capabilities.md) |

## License

[MIT](LICENSE) © 2024 OpenClaw4J
