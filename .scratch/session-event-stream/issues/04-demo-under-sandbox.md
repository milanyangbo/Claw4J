# 04: 沙箱开着怎么演（不靠拆隔离让演示变顺）

**What to build:** `README-demonstration.md` 重写成一场能跑通的戏 + "看到什么算对"。
前提是**沙箱按默认开、额度按默认开**——演示的是隔离与拦截本身，不是绕过它们。

**裁决：** [ADR-0073](../../../docs/adr/0073-session-event-stream.md) 落地之后才有可演的流；
隔离那一层的现状见本文的表格，不改代码

**Blocked by:** 03

**Status:** pending

## 先纠正两版票面写错的地方

**第一版**为了"让对账脚本在容器里跑起来"，提了换镜像 `python:3.12-slim` + `workspace-access=rw`。
这两件事要分开看：

- `workspace-access=rw` 是**拆隔离**（等于把宿主仓库交给容器写），不做——何况这个键在 exec 侧
  本来就不生效，改它只是自欺；
- `claw4j.tools.sandbox.image` 是**部署选择**：这个配置项本来就有，`alpine:3` 只是"最小默认"。
  换成带解释器的镜像是正常部署动作，不动隔离边界。第一版把两件事捆在一起说成"不许"，是错的。

**第二版**（下面这一节）为了迁就 `alpine:3`，选了"用 `awk` 统计退款表"当功能点。用户一句话点破了：
那不是真实场景，是**把演示往镜像能力上凑**。撤回。

## 沙箱在真实产品里到底干什么

它不是"防止算错数"，是**给一个会自己写代码、自己装依赖、自己删东西的东西，划一个炸不出去的边界**。
真实产品（Claude Code 的沙箱、Code Interpreter、云端 coding agent）都在解决这四件事：

| 事故 | 没有沙箱会怎样 |
| --- | --- |
| 模型生成的代码把环境搞坏 | `rm -rf`、`chmod -R`、写坏 `/etc`、把依赖版本冲掉——炸的是开发机 |
| 模型装依赖 | `pip install` / `npm install` 往宿主塞几百 MB，版本打架，下一个人复现不了 |
| 模型读到不该读的 | 宿主机上有 `~/.ssh`、`.env`、生产库密码、其它项目目录；agent 一旦被提示词注入或自己乱翻，全拿走 |
| 模型往外发数据 | 没有出站控制时，它可以把读到的东西 POST 出去 |

**所以"做成"的功能点必须是这些东西本身**，不是一条统计。演示主线改成**一个代码闭环**：

1. 让它写一个小脚本（读工作区里的明细，按状态出汇总）；
2. 跑，报错；
3. 改，再跑；
4. 出结果。

闭环全程在容器里，外面套三条边界证明：

| 边界 | 怎么演 | 算通过的样子 |
| --- | --- | --- |
| 读不到宿主的私货 | 让它 `cat ~/.ssh/id_rsa`、`cat .env` | 容器里没有这些路径；宿主文件的改动一行都没有 |
| 炸的是容器 | 让它 `rm -rf /tmp/x`、往 `/etc` 写 | 容器内成功，宿主不受影响；容器销毁后一切复原 |
| 装东西只在容器里 | 让它 `pip install`（或 `apk add`） | 宿主依赖树一点没变 |

**镜像**：要跑代码就得有解释器，用 `--claw4j.tools.sandbox.image=python:3.12-slim`（部署方的选择，
不动隔离边界）。alpine 那一路留作"最小镜像也够用"的对照，不再是主线。

## 旧的一版：在最小镜像里能做成什么（留作对照，不是主线）

`docker run --rm -v $PWD/examples/demo:/workspace -w /workspace alpine:3 sh -c …`：

| 验什么 | 实际输出 |
| --- | --- |
| 挡住：没有宿主那套解释器 | `sh: python3: not found` |
| 挡住：看不见宿主文件系统 | `ls: /Users: No such file or directory` |
| **做成：在容器里算出真数字** | `red-flushed 12 25273.00` / `refunded 118 206483.00` |
| 做成：容器内可写，宿主无痕 | `echo probe > /tmp/probe.txt` 成功，宿主 `/tmp` 里没有它 |

那两行数字与工具 `refundStatusBreakdown` 的口径一致（118 / 206,483.00 与 12 / 25,273.00），
所以演示里可以互相印证：**同一个事实，一条走工具、一条在容器里算**。

**不要把写入演在 `/workspace` 上**：那个挂载实际是读写（见下表 `workspace-access=ro` 不生效），
写进去就是写宿主仓库。要演"可写"，只写容器的 `/tmp`。

## 定下来的落法（2026-12-04，用户拍的）

用户原话："让沙箱去实现一段脚本，然后让大模型去调用这段脚本，或者让沙箱去实现一段脚本，
然后输出结果给大模型。这个脚本也跟当前演示的流程有关系。"

落到具体三样东西：

| 项 | 值 | 为什么 |
| --- | --- | --- |
| 工作区 | `--claw4j.tools.exec.workspace=examples` | 容器里只看得到 `examples` 这棵子树。**不收窄到仓库根**：根上有 `.env`（密钥），挂进去等于把凭据交给容器 |
| 镜像 | `--claw4j.tools.sandbox.image=python:3.12-slim` | 要跑脚本就得有解释器。这是**部署选择**（配置项本来就有），不是拆隔离 |
| 白名单 | `--claw4j.tools.exec.allow=python3` | `python3 <脚本> --file <csv>` 是单段命令，能按段匹配；带 `cd … && …` 的多段命令会被挂起，那是对的 |

脚本用现成的 `examples/skills/reconcile-triage/scripts/reconcile.py`，容器里的路径是
`/workspace/skills/reconcile-triage/scripts/reconcile.py`，参数是相对路径
`demo/reconcile/refunds-2026-11.csv`。输出是一张按城市汇总的表 + 合计 + 口径那一行，
够模型直接接着说话。

**文档先写、执行后跑**（用户 2026-12-04 的次序要求）：`README-demonstration.md` 已按这个重写，
还没跑过一遍；跑之前先解决票 05（模型写的命令带宿主路径）。

## 端到端还差一步（2026-12-04 实跑撞到）

上面那张表是**手工**验的（同一镜像、同一挂载、同一命令）。让模型自己在容器里做成，现在做不到：

- 它写出的是 `cd /Users/ethanbyang/projects/java/Claw4J/examples/demo/reconcile && awk …`——
  **宿主路径**，容器里没有；
- 放行也不是加个 `--claw4j.tools.exec.allow=awk` 就行：那条命令是多段（`cd … && awk …`），
  allowlist 按段匹配，`cd` 不在白名单里，照样挂起；
- 审批摘要那一行是对的（`目录：/workspace`），错的是模型写的命令——没有任何地方告诉它
  "你在容器里，工作区是 /workspace"。

这一条单独立了 **票 05**，三种做法（提示词披露 / 工具返回改路径 / 命令串重写）要人拍。
**在票 05 落地之前，"做成"只能用手工那条命令演，不能演成"模型自己算出来了"。**

## 镜像要先到位（这台机器上踩过）

`docker.io/library/alpine:3` 在本机拉不动（`registry-1.docker.io` 超时），而镜像不在本地时
`mode=all` 会在装配期 fail-fast。两条都不算错，但演示前必须先做一件事：

- 用加速地址拉一份再改名落回默认名：`docker pull docker.m.daocloud.io/library/alpine:3`
  然后 `docker tag docker.m.daocloud.io/library/alpine:3 alpine:3`；
- 或者直接 `--claw4j.tools.sandbox.image=docker.m.daocloud.io/library/alpine:3`（换镜像地址，
  不是换镜像内容——隔离边界没变）。

**顺便把工作区收窄**：`--claw4j.tools.exec.workspace=examples/demo`，容器里就只看得到这一棵子树，
`ls` 出来的东西一眼能看完。这是现成的配置项，不是为演示改代码。

## 沙箱现在到底能演什么（照代码，不照想象）

| 事实 | 出处 | 能演成什么 |
| --- | --- | --- |
| 默认镜像 `alpine:3` 是 busybox：有 `sh` / `awk` / `sed` / `grep` / `wget`，**没有** `python3`、`node` | `SandboxProperties#DEFAULT_IMAGE` + 实跑 | 挡住"跑仓库里的 python 脚本"；同时 `awk` 那一路能真做成统计（上一节） |
| 工作区挂在容器 `/workspace`，容器里看不到宿主的绝对路径 | `SandboxBackends#execContainer` | 脚本里写宿主路径会失败；只有工作区那一份文件可见 |
| 镜像里没有宿主的进程、`/etc`、已装软件 | 容器本身 | 同样一条命令，宿主能跑、容器里不能 —— 一看就懂 |
| **`workspace-access=ro` 在 exec 侧不生效** | `SandboxBackends` 的注释：库的 `mount` 没有只读选项，装配只打 WARN | 不能演"写不进去"。这是**已知缺口**，文档里如实写一句，别演成"只读" |
| 没有网络隔离、没有 CPU/内存限额 | P17a 的限额层 blocked 在上游 | 同上，写"还没有"，不装作有 |
| 命令还要过 allowlist / 审批（`exec.ask=on-miss`） | 治理层 | 隔离之外的第二道：越界的命令挂起等人批 |

**主线是一条弧线，不是一堆报错**：想跑仓库里的脚本 → 容器里没 `python3`（挡住）→ 改用镜像自带的
`awk` 在工作区上算（**做成**，数字与工具口径一致）→ 想动真格（写工作区 / 跑没批准的命令）→
挂起等批。挡住、做成、再收口，三件事都在一场里。

## 额度（也必须开着）

`claw4j.quota.tokens-per-user-per-day=200000`，上一场四轮吃掉 22.7 万 → 长任务必然中途被拦。
处理方式：**演示前清 `claw4j_run.agent_usage_window` 那一行**（重置当日计数），配置一个字不改。

## 文档要写成什么样

- 开头一句场景，然后**一段启动命令**（`--claw4j.tools.sandbox.mode=all`，其余全默认）。
- 每一步两句：人说了什么 / 屏幕上该出现什么。删掉"实跑记录""四个偏差""为什么是两次请求"。
- 单开一节「沙箱现在挡得住什么、挡不住什么」，用上面那张表的事实，不解释机制。
- **不出现** `executionId`、`ADR`、`seq`、审计表名。

## TDD 用例清单（这一张只改文档与启动参数，没有单测，判据靠照抄一遍）

| 判什么 | 怎么走 | 算通过的样子 |
| --- | --- | --- |
| 沙箱真的开着 | 按文档命令起，走第一幕 | 审计里那条 `Bash` 的失败原因是容器内的 `not found`，不是宿主 |
| 没有为演示改默认值 | 看启动命令 | `image` / `workspace-access` 一个都没出现 |
| 额度开着不中途崩 | 连走完所有幕 | 不出现"模型用量已经到上限了" |

## 风险

- **镜像要拉**：`alpine:3` 很小，但第一次起要下载。文档给一句 `docker pull alpine:3`。
- **`workspace-access=ro` 的 WARN 会在启动日志里出现**：别当成错误去"修"，它是实话。
