# 票 04：沙箱部署里批准之后也取得到工具

**Status:** resolved

**裁决来源：** ADR-0053 裁决 2（批准后由框架执行）。本票只补用例，不改实现。

## 一句话

`CatalogPlanRunner` 用 `withSandboxed(...)` 重建清单这件事，**现在没有一条用例钉着**：
把那一行改回 `false` 或 `anonymous()`，全仓仍然全绿，而实例上会变成"批了之后取不到工具"。

## 事实

- `CatalogPlanRunner.run` 第 58-59 行按 `ToolPolicyContext.of(channel, owner).withSandboxed(sandbox != null && sandbox.containerized())` 取清单。
- `ApprovalFlowTest#runner()` 传的是 `null`，即 `sandboxed=false` 这一支——**沙箱那一支从没跑过**。
- 这条不是"锦上添花的覆盖"：`ToolPolicyContext#sandboxed` 决定 exec 后端选容器还是本地，
  开沙箱的部署里 `Bash` 只在 `sandboxed=true` 时进清单。取不到时 `orElseThrow` 会抛
  「批准之后取不到工具」，用户看到"批了但没执行"。
- 票 02 当时就把它列进「缺口」并写了"现在靠代码读得对维持"。

## 方案

**只加用例，不动生产代码。** 用例里：
- 清单函数写成 `context -> context.sandboxed() ? List.of(bash) : List.of()`，
  这样"取到"就只可能来自 `withSandboxed(true)`；
- `CatalogPlanRunner` 传 `new SandboxProperties(Mode.ALL, ...)`（`containerized()` 即 `mode != OFF`）。

第二条钉 `orElseThrow`：取不到时**报错**，不许换成清单里随便一个同名工具——
换了就是执行了一件没被批过的事。

## TDD 用例清单

| 判什么行为 | 用例名 | 先红的样子 |
| --- | --- | --- |
| 沙箱部署里批准之后取得到沙箱专属工具，并真的跑了一次 | `ApprovalFlowTest#aSandboxedDeploymentFindsTheToolAfterApproval` ✅ | 把 `CatalogPlanRunner` 第 59 行的 `withSandboxed(sandbox != null && sandbox.containerized())` 改成 `withSandboxed(false)`，**只有这条红**（其余用例沙箱档是 `null`，不受影响） |
| 取不到工具时按失败上报，不拿清单里别的同名工具顶替 | `ApprovalFlowTest#anApprovedCallFailsWhenItsToolIsGoneInsteadOfSubstituting` ✅ | 把 `orElseThrow(...)` 改成 `.orElse(list.get(0))`，这条红（现在会"成功"跑一个没被批的工具） |

复核：2026-12-01 `./mvnw -o clean verify` 全绿——1089 用例，失败 0 / 错误 0 / 跳过 0（原 1082 + 本票新增）。

## 缺口

- 只钉 `mode=ALL` 这一档。`NON_MAIN` 在装配层是"配了启动即失败"，不属于本票。
- 这条用例证明的是"清单按沙箱档重建"，**不证明容器真的起来了**——那要 docker，
  属于沙箱自己的票，别在这张票上勾。

## 验收

- 两条用例各自按上表的"先红的样子"红过一次，再回退到绿。
- `./mvnw -o clean verify` 全绿；`scripts/check-ticket-cases.sh` 通过。
