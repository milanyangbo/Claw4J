# 02: 通道凭据半配 → 启动失败并点名缺哪个键

**What to build:** 某个通道 `enabled=true`、凭据**填了一部分但没齐**（例如只填 `FEISHU_APP_ID`
漏了 `FEISHU_APP_SECRET`）时，进程起不来，消息里点名通道与缺的键。现在这种情况整块不装配，
启动日志里一句话都没有——你会以为接上了，直到有人说「机器人在线但不回话」。

**裁决：** [ADR-0066](../../../docs/adr/0066-config-fail-fast-and-usable-defaults.md)

**Blocked by:** —

**Status:** resolved

## 做什么

1. **四个通道的 Properties 各加一个「缺哪些键」**（照 `ObservabilityProperties.Langfuse#missing()`
   的形状，返回形如 `app-secret` 的短键名，齐了返回空）：
   - 飞书：`app-id` / `app-secret`
   - 企微：`corp-id` / `corp-secret` / `agent-id`（0 算没填）/ `token` / `encoding-aes-key`
   - 钉钉：`client-id` / `client-secret` / `robot-code`
   - Slack：`signing-secret` / `bot-token`
2. **新建 `claw4j-app/.../ChannelCredentialCheck implements InitializingBean`**（与
   `SessionBoundaryCheck` 同一形状，`ObjectProvider` 拿五个通道配置）：
   `enabled && 部分非空 && 有缺项` → 抛 `IllegalStateException`，一条消息里列出所有半配的通道，
   每个带全名键与缺项。
3. **判据必须窄**：`enabled=true` 且**凭据全空** = 这个通道没开，不报错（本地默认就是这样）；
   `enabled=false` 一律不管。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 半配（只给 app-id）→ 抛，消息里点名 `app-secret` | `ChannelCredentialCheckTest#halfConfiguredChannelRefusesToStart` | 现在不抛，`configured()` 返回 false 就完事 | ✅ |
| 凭据全空 → 不抛（本地默认） | `ChannelCredentialCheckTest#emptyCredentialsMeanTheChannelIsOff` | 现在也不抛，这条是**守**：防止把判据写成「缺凭据就失败」 | ✅ |
| 凭据齐全 → 不抛 | `ChannelCredentialCheckTest#namesEveryHalfConfiguredChannel` | 同上，守 | ✅ |

复核：2026-12-02 `-Dtest=ChannelCredentialCheckTest` 3/3 绿（实现前 3/3 红，`verify` 是空方法）。

复核：待跑

## 缺口

- **只验「填没填」，不验「填得对不对」**：app-id 写错一个字符照样能启动，要等长连接的
  `ready-timeout` 到了才在日志里说连不上。验真伪要发一次请求，那是运行期的代价，本票不做。
- **`enabled=false` 而凭据填全不报错**：那是「配好了但先关着」，是合法状态。
