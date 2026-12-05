# 票 03：行内等待（同步阻塞）＋ 原生审批页的最小服务端形态

**Status:** deferred（2026-12-01 决定暂不做：服务端占线程的代价大于收益；票 01 + 02 已覆盖功能，等真有原生 UI 再启）

**重新启用的前提：** 有一个"能持续拉状态"的客户端（桌面端 / 页面长轮询 / SSE 长连接）。届时本票的第 1 步
（`Approvals.await`）可以退化成**服务端不占线程**的两种形态之一——见文末「不占线程的两种等法」。

**裁决来源：** ADR-0053「不做」一节（服务端不做行内等待）。本票据此 deferred，但把将来启用的形态写死在这里：
**短轮询起步**，需要更低延迟再上 `DeferredResult` 长轮询。真做时依赖票 01（固定文案）与票 02（`ApprovedExecutor`）——
两条路必须共用同一个执行器，否则「批完谁跑」会分叉。**本票不做前端工程**。

## 事实

| 项 | 现状 | 出处 |
| --- | --- | --- |
| 审批等待 | 无等待原语：落库即返回，靠 `wake()` 后续叫醒 | `JdbcApprovals.ask()` / `wake()` |
| HTTP 流超时 | 60 秒（SSE 一次连接的上限） | `HttpChannelProperties.streamTimeout` `:38` |
| 审批有效期 | 10 分钟 | `ApprovalProperties.ttl` `:32` |
| 冲突（当前配置下） | 阻塞 10 分钟会被我们自己设的 60 秒流超时先掐断——**是配置问题，不是协议限制** | 上两行 |
| 真正不能等的通道 | 飞书 / 企微 / 钉钉回调要求 5 秒内 ack，超时重推 → 这条路**只能异步** | 平台约束（OpenClaw 也是这么分的） |
| 可以一直等的形态 | 桌面端 / CLI 长驻进程 + 同进程弹窗（WorkBuddy、Claude Code）：审批框挂着直到点，上限是审批有效期或使用者关掉会话 | 实测（用户 2026-12-01 观察） |
| 我们的 SSE 上限是可配项 | `streamTimeout=60s` 由心跳续，不是硬边界；同步 `/api/chat` 则要防占死 servlet 线程与网关 idle timeout | 同 `HttpChannelProperties:38` |
| 已有 HTTP 面 | `GET /api/approvals/{id}`（读状态）、`POST /api/approvals/{id}`（落决定） | `ApprovalController:66`、`:93` |
| 通道能力抽象 | `ApprovalCards`（`channel()` + `announce()`），已按通道装配 | `JdbcApprovals` 构造参数 `cards` |
| OpenClaw 判据 | 「能送达审批」就 `wait within the current tool call`；显式请求 follow-up 才 immediate return | `docs.openclaw.ai/tools/exec` |

也就是说：**渲染与决定这两半已经有了，缺的是「等」和「一个页面」**。

## 步骤

1. `Approvals.await(id, timeout)`：同进程用内存信号，跨进程轮询 200ms（走 `ix_approval_request_lookup`）。
   审批低频，轮询够用；`LISTEN/NOTIFY` 留作后续优化，不在本票里做。
2. 通道能力加一档 `supportsLongWait()`（默认 false）：SSE 与将来的本地进程/原生 UI 返回 true，
   webhook 回调显式 false。这一位决定配置能不能升到 `until-decision`。
3. 三档等待，由**通道能力**决定，配置只能降档不能越权：
   - `never`（**默认**，行为与今天一致）
   - `bounded`：有上限（`wait-timeout`，默认 30 秒），适合同步 HTTP / 脚本调用。启动时校验它小于通道声明的 idle 上限。
   - `until-decision`：一直等到决定或审批有效期到期（`approval.ttl`，默认 10 分钟）。要求通道声明
     `supportsLongWait()`——SSE（心跳续）与将来的本地进程/原生 UI 可以，webhook 回调**声明为不支持**。
     把 `until-decision` 配到 webhook 通道上，启动即失败。
4. 长等不能挂住 servlet 线程：SSE 走已有流 + 心跳；同步请求用 `DeferredResult`（异步 servlet）释放线程。
   等待并发上限（信号量，默认取连接池的 1/4），超出直接走异步，**不排队**——排队等于把线程池堵死。
5. 超时降级：返回 `approval-pending` + **同一个编号**，不新建一条、不丢弃；后续批准仍由票 02 的执行器跑。
6. 极简页面：`GET /api/approvals/{id}/page` 渲染命令原文 + 「允许一次 / 以后都放行 / 拒绝」三个按钮，
   提交打 `POST /api/approvals/{id}`。纯服务端渲染，不引前端构建链。
7. 阻塞与异步共用票 02 的 `ApprovedExecutor`。

## 判据

| 判什么 | 怎么判 | 先红的样子 |
| --- | --- | --- |
| 批了就当场拿到结果 | 页面点「允许一次」→ 原请求返回的是命令输出，不是「等审批」 | 返回「已登记审批」 |
| 超时降级不丢 | `bounded` 下 30 秒不批 → 返回 `pending` + 编号；之后批准仍能执行一次 | 编号变了，或降级后批准无效 |
| 长等靠心跳活着 | `until-decision` 在 SSE 上挂 90 秒，第 61 秒之后仍收得到事件，第 90 秒批准仍能执行 | 60 秒被自己的 `streamTimeout` 断掉 |
| 长等不越权 | `until-decision` 配到 webhook 通道 → 启动失败并指出该通道不支持 | 启动成功，回调被平台重推 |
| `bounded` 配错早暴露 | `wait-timeout=PT2M` 且通道 idle 上限 60s → 启动失败并列出两个值 | 启动成功，运行时被中间层截断 |
| 线程池不被占死 | 50 个并发等待，超上限的直接走异步 | 连接池打满、其他请求排队 |
| 两条路行为一致 | 同一命令走阻塞与走异步，审计字段相同 | 阻塞路径少写 `approval_id` |

## TDD 用例清单

用例加进现有类（遵守单文件 `@Test` 上限 26）：

| 判什么行为 | 落在哪 | 先红的样子 |
| --- | --- | --- |
| 批后当场返回真实结果 | `claw4j-app` `ApprovalFlowTest`（阻塞模式） | 返回 pending |
| 超时降级、编号不变 | 同上 | 新建一条审批 |
| `until-decision` 配到不支持长等的通道则启动失败 | `claw4j-app` `BuildContractTest`（这类「配置约束」它已有先例） | 启动成功 |
| 等待并发上限生效 | `claw4j-app` `ExecApprovalTest` | 无限等待 |

## 验收

- `./mvnw -o clean verify` 全绿（带 `.env`）。
- `local` 端到端两遍：
  - `bounded`：起实例 → 页面打开一条待批 → 点允许 → 原请求拿到真实输出；同一条不批，30 秒后降级、再批仍执行一次。
  - `until-decision` + SSE：起实例 → 发一条要审批的请求 → 61 秒后再点允许 → 请求仍未断、拿到真实输出。
- 默认配置下（`wait=never`）行为与今天完全一致——本票是加档，不改默认。

## 不占线程的两种等法（重新启用时从这里选，不选阻塞线程）

服务端「等」这件事有三种形态，成本差一个量级；从外面看它们完全一样——工具调用就是晚一点返回。

| 形态 | 谁在等 | 占什么 | 代价 |
| --- | --- | --- | --- |
| 阻塞一个线程 | worker 线程 `Future.get()` | 一个线程 | 桌面端每用户一个可忽略；服务端 50 个并发就把池子吃完 |
| 短轮询 | 什么都不占，服务端**立刻返回**当前状态 | 一次普通请求 | 延迟最多一个间隔；请求量 = 1/间隔/等待中的工单 |
| 长轮询 | 请求挂住到状态变化或超时 | **一个挂起的请求**——必须用异步 servlet（`DeferredResult`）才不占线程；写成同步方法就退回第一行 | 低延迟、低请求量，但依赖容器异步能力 |
| SSE 心跳 | 不占线程（连接槽） | 一条连接 | 要防网关 idle timeout |

**结论：先短轮询，需要更低延迟再升长轮询。**

- 短轮询：客户端 `GET /api/approvals/{id}` 每 2 秒一次，服务端只做
  `select status from claw4j_run.approval_request where id = ?`（主键索引已在）。审批是低频操作，
  2 秒延迟对"点完看结果"完全够，请求量可忽略，**服务端零新机制**。
- 长轮询（将来）：新增 `GET /api/approvals/{id}/wait?timeout=30`，用 `DeferredResult` 挂住，
  状态变化时由 `decide()`/清扫器 `setResult()` 唤醒。注意：**如果写成同步 controller，长轮询就退化成"占一个线程"**，
  那就回到本票被 deferred 的原因了。

## 与原生 UI 的关系

本票只做「服务端能等 + 有一个能点的页面」。真做 UI（消息流、卡片样式、审批中心）是后面独立的一件事；
那时它接 `GET /api/approvals/{id}` 与 `POST /api/approvals/{id}`，并让所在通道的 `supportsLongWait()` 返回 true，
就能拿到 `until-decision` 这一档——也就是 WorkBuddy / Claude Code 那种「审批框一直挂着，直到你点」的效果。

## 追加（2026-12-05）：补上「按会话列待批」的出口，本票仍 deferred

**起因**：`GET /api/approvals/{id}` 要先有编号，而编号只出现在待批那一轮的文案与 SSE 事件里。
演示探针、值班脚本、看板都拿不到编号，只能直连 `claw4j_run.approval_request`——等于把表结构
当成对外接口。

**已做**（不改变本票的 deferred 状态，也不做等待）：
- `Approvals#pending(PendingQuery)`：按发起人 / 通道地址 / 会话键收窄，只列 `status='pending'` 且未过期的，
  按 `requested_at` 倒序，条数上限 200、默认 50。
- `GET /api/approvals?owner=&chat=&sessionKey=&limit=`：`chat` 由 `HttpPrincipalResolver#chatId`
  翻成 `http:<chatId>`，与库里 `chat_ref` 同一形状。
- 判据：`JdbcApprovalsTest#pendingListsOnlyOpenRequestsAndNarrows`（真库：过期的不列、条件真的收窄、
  limit 生效）、`HttpEndpointsTest#pendingRequestsAreListedForOneChat`（chat 的翻译）。

**没做**：等待（`await`）、页面、长轮询——它们仍按本票原文 deferred。
