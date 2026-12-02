# 01: 有人要用审批却没审批人 → 启动失败

**What to build:** `claw4j.approval.required-tools` 非空、而 `claw4j.approval.approvers` 是空名单时，
进程起不来，消息里点名这两个键并给出两种填法。现在这种部署能起来，然后每个标了审批的工具都
100% 用不了：请求挂到 `ttl` 过期，再按「没批」拒。

**裁决：** [ADR-0066](../../../docs/adr/0066-config-fail-fast-and-usable-defaults.md)

**Blocked by:** —

**Status:** resolved

## 做什么

1. **`ApprovalProperties` 加启动校验**（`@PostConstruct`，与 `FeishuChannelProperties#validate` 同一形状）：
   `requiredTools` 非空且 `approvers` 为空 → 抛 `IllegalStateException`，消息里带：两个键的全名、
   当前 `required-tools` 的内容、「飞书填 open_id / HTTP 填用户名」、以及「或者把 required-tools 清空」。
2. **删掉 `JdbcApprovals` 构造里那条无条件 WARN**。它的条件是「审批人为空」，而默认部署就是空的
   ——这条 WARN 在每台机器上都会打，真正出事时没人会注意。删除之后由第 1 条接管：
   没人要用审批时安静，有人要用时起不来。
3. `application.yml` 的 `approval.approvers` 注释要跟着改准：现在写的是「启动日志有一条 WARN」。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 有工具要审批而没人能批 → 抛，消息里带两个键名 | `ApprovalPropertiesTest#refusesWhenToolsRequireApprovalButNobodyCanApprove` | 现在不抛，只是构造成功 | ✅ |
| 没有工具要审批、审批人也空 → 不抛（默认部署照常起） | `ApprovalPropertiesTest#staysQuietWhenNothingNeedsApproval` | 现在也不抛，这条是**守**：防止把判据写成「审批人为空就失败」 | ✅ |
| 有工具要审批、审批人也填了 → 不抛 | `ApprovalPropertiesTest#allowsWhenBothSidesAreFilled` | 同上，守 | ✅ |

复核：待跑

## 缺口

- **不校验审批人是否真实存在**：`approvers` 里写一个不存在的 open_id / 用户名，只能等到第一次
  审批时才发现没人能批。要校验得查通道通讯录，那是另一个付费接口，本票不做。
