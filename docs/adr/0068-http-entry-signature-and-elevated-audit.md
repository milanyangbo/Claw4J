# ADR-0068：HTTP 入口签名，与 `elevated` 的默认值和留痕

**日期**：2026-12-03
**状态**：proposed

## 背景

两件事在 2026-12-03 的安全评审里被定为 P0/P1，指向同一个问题：**谁在调用这个进程，事后能不能查**。

一、**HTTP 通道没有鉴权**。`X-Claw4j-User` 就是身份，`HttpChannelProperties` 的注释自己写着
"这台服务无从判断那个头是不是网关写的"。`users` 白名单只回答"知道地址的人能不能触发"，
不回答"你是谁"。多租户押后之后，这是唯一的信任边界。

二、**`elevated` 的默认值把逃生门变成了正门**。ADR-0067 把它改成 `allow-from: ["*"]`，
于是任何能发消息的人都能发 `/elevated full`——而 `full` 的语义就是"这一段不再问人"。
更麻烦的是切换**没有留痕**：`Elevations` 与 `ElevatedCommand` 里没有一条日志，`SlashCommands`
也不写审计。有人开了 `full`、跑完、到点失效，事后查不到他什么时候开过。

## 可选方案（签名）

| 方案 | 做法 | 问题 |
| --- | --- | --- |
| A 什么都不做 | 要求部署把业务口只暴露给网关 | 没有任何东西保证这件事；昨天实测的 README 命令就是"裸奔也能跑" |
| B 内置 HMAC 共享密钥 | 网关与服务共享一把密钥，请求带 `(timestamp, signature)` | 只能证明"调用方是网关"，不能证明用户；密钥轮换有窗口 |
| C JWT / OIDC 校验 | 服务自己验签令牌，读 `iss/aud/sub` | 要引身份提供方与 JWKS 拉取，跟"先在 app 模块加一个简单校验"的诉求不匹配 |

## 裁决

### 一、先做 B：HMAC-SHA256 共享密钥

- 范围：`/api/**` 全部（`chat`、`chat/stream`、`sessions`、`approvals`、`audit`），不只问答。
- 规范化串：`METHOD \n PATH \n TIMESTAMP \n USER \n sha256hex(BODY)`。
  **`USER` 必须进串**：只签路径与报文的话，"签名对、用户被改"是通的，而身份现在就是这个头。
- 头：`X-Claw4j-Timestamp`、`X-Claw4j-Signature`；时间窗默认 5 分钟。
- 比较用 `MessageDigest.isEqual`（定长），照 `DingtalkSignature` 的写法；空密钥且开关打开 → **启动失败**，
  不接受"空 key 也能算出签名"这种静默放行。
- 开关默认 `false`：这一步是"可以开"，不是"必须开"。打开而没给密钥才是失败。
- 关闭时启动打一条 WARN，写明"这个进程信任任何能到达端口的人"。

**重放窗口是已知缺口**：窗口内截获的 `(timestamp, signature)` 可配任意同路径报文重放。补 nonce 要有
共享存储（Redis 已有），留作退场条件之外的后续项，不塞进这一版。

### 二、`elevated` 收回默认，切换必须留痕

- `application.yml` 的 `allow-from` 改回 `[]`（谁都不许）；`application-local.yml.example` 显式写
  `["*"]`，演示照旧能跑。
- 切换写进 `claw4j_run.audit_event`：新增 `kind='elevated'` 与 `action='elevated.changed'`，
  记 `from → to`、到期时刻、会话键、发起人。**这需要一次迁移**（那张表是三处 check 约束的闭合词表，
  不扩词表写不进去）——不是"打一行日志"那么简单，如实计价。

被否掉的替代：只打结构化日志（`log.warn` + 一个计数器）。理由是审计要回答"谁在什么时候把审批关过"，
而这个问题的答案必须和被拦、被批的记录在同一个账本里；拆成两处，查的时候要拼。

## 代价

1. **密钥轮换有窗口**：单密钥，换的时候旧请求会失败。要么接受一次短暂中断，要么把"新旧两把同时认"
   留到下一版。
2. **它只证明网关，不证明用户**。用户仍来自被签名的头——至少不能改，但"网关自己写错"它挡不住。
3. **`audit_event` 要动约束**：`kind`、`action`、`action_status` 三处 check 各加一项；漏一处，
   第一行 `elevated.changed` 就写不进去，而症状是"切换成功、审计没有"。
4. **`allow-from: []` 之后本地要显式配**：只带 `local` profile 就有 `*`，直接 `java -jar` 不再能提权。

## 退场条件

- 接上正式的身份提供方（JWT/OIDC）时，HMAC 退成"网关模式"里的一种，不是唯一路径。
- `elevated` 若被角色体系取代（谁能提权由角色决定），这一族命令与它的审计动作一并删。
- nonce 补上之后，"窗口内可重放"这条代价从本 ADR 移除。
