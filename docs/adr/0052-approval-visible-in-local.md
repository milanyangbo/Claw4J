# 0052 演示部署默认打开审批：一个写工具当靶子，两个审批人

- Status: accepted
- Date: 2026-12-01
- 裁决：在 `local` 这份演示配置里把审批**打到"起完就能撞见"**——`approval.required-tools` 指向一个
  专用 MCP server 的两个写工具（`approval_refund` / `approval_export`），`approvers` 给两个人，
  `tools.exec.mode` 从 `full` 改成 `ask`。**框架默认值不动**（`application.yml` 里 `exec.mode` 仍是
  `full`、`required-tools` 仍是空）：那是"装了不配也安全"的最后一道，演示部署才是"要能看见"的地方。

## 背景

审批这套东西在代码里是完整的：表（`claw4j_run.approval_request`）、闸（工具回调）、卡片与接口
（`/api/approvals`）、批准后回到原对话续跑、一次性兑现、审计带 `approval_id`、禁自批。**但它默认是关的**：

- `claw4j.approval.required-tools` 空 → 一个工具都不拦；
- `claw4j.tools.exec.mode` 默认 `full` → 命令执行不判白名单、不问人；
- `claw4j.approval.approvers` 基座空 → 谁都批不了（`local` 里已经填了 `ethan`，但只有一个）。

后果是：起一份 `local`，**没有任何一句话能把这条链走通**。验收手册里 C2 要改两个参数才有得批，
C4 要把 `TodoWrite` 塞进名单——而 `TodoWrite` 是控制流工具，批它更像在验机制，不像在验"写操作要人点头"。

用户的原话是"填上参数、加一个 MCP 服务专门验证权限、exec.mode 别用 full，这样才能验证功能跑通"。
这条裁决就是照这个做的。

## 裁决

1. **加一个专用 MCP server**：`examples/mcp/approval_mcp_server.py`，零第三方依赖（与 `demo` 那套同骨架）。

   | 工具 | 性质 | 为什么是它 |
   | --- | --- | --- |
   | `approval_refund` | **写**，落一行 JSONL | 有可见副作用，"到底执行没有"可判定——只看回话会分不清"批了没跑"和"跑了" |
   | `approval_export` | **批量**，参数 `rows`（默认 1000） | 一次调用一张卡：验"批量没有阈值"这件事本身 |
   | `approval_peek` | 只读 | 同一台 server 上的对照：**不进名单**，不该产生审批行 |

2. **`local` 里三处一起填**（写进入库的 `application-local.yml.example`，本地那份同步）：

   | 键 | 值 | 理由 |
   | --- | --- | --- |
   | `claw4j.approval.required-tools` | `[approval_refund, approval_export]` | 按工具名，两个写工具各一条 |
   | `claw4j.approval.approvers` | `[ethan, approver-1]` | 发起人不能自批，所以至少要两个能批的人 |
   | `claw4j.tools.exec.mode` | `ask` | 白名单空 = 每条命令都要点头，这是最容易被看见的一档 |

3. **框架默认值不动。** `application.yml` 的 `exec.mode: full` 与空的 `required-tools` 保留：
   - `full` 是照 baseline 的既有裁决（`docs/agents/guardrails.md` 记着：推荐档 `auto` 需要原生复核器，
     我们没有），改它等于替所有部署做决定；
   - `required-tools` 出厂空着，是因为"哪些动作算重"是部署的业务判断，框架猜不了。
   两份配置的差别要在文档里写明，否则下一个人会以为 `full` 是漏配。

## 代价

- **本地每条 `Bash` 都要人点头**。演示脚本里凡是让模型跑命令的地方都会多一张卡。想少问就配
  `claw4j.tools.exec.allow`（白名单命中直接跑），或者起实例时用 `--claw4j.tools.exec.mode=full` 临时放宽；
  这两个都是刻意动作，不是默认。
- **多一个 MCP 子进程**：启动多一次握手（python3，毫秒级）；工具目录多三个工具，检索多三份描述。
- **演示数据落盘**：`approval_refund` 往 `<tmp>/claw4j-approval-demo/refunds.jsonl` 追加，`approval_export`
  往同一目录写一份 CSV。它们是验收证据，**不要顺手删**（用户要自己复跑）。

## 不做什么

- 不给"写工具"自动判定（名字里带 create/update/delete 就拦）：名字是约定，不是语义；`approval_peek`
  与 `approval_refund` 的区别只有人知道。名单必须是显式的一份。
- 不改 `approvers` 的框架默认值：写死一个默认审批人等于给某个账号天然授权。
- 不做批量阈值：这一票只让"批量"这件事**可见**（批 N 行一张卡），阈值是另一票。

## 缺口（不勾进本票验收）

- 语义维度：同一个工具名里的 `DELETE` 与 `SELECT` 仍然分不开（`querySales` 靠工具内部的 SQL 校验）。
- 执行失败时批准已被 `redeem` 用掉，要重批。
- 子 Agent / 定时任务没有可续跑的对话（`Reached.SILENT`），批了也不会自动接着做。
- 没有批量审批界面：接口是单条 `GET/POST /api/approvals/{id}`。
