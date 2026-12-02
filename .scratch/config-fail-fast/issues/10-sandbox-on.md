# 10: 沙箱默认 on

**What to build:** `claw4j.tools.sandbox.mode` 默认 `on`：命令进容器跑，不再跑宿主。
装配期探 Docker，探不通就启动失败（不回落宿主——回落会让人以为有隔离，其实没有）。

**裁决：** [ADR-0067](../../../docs/adr/0067-defaults-all-on.md)

**Blocked by:** —

**Status:** resolved

## 做什么

1. `application.yml`：`mode: ${CLAW4J_SANDBOX_MODE:on}`。注释写清三件事：
   - 要 `backend=docker`（`ssh` 未实现，配了即失败）；
   - 镜像要带 POSIX shell、`sleep`、可写 `/tmp`，默认 `alpine:3`；没有工具链时换镜像；
   - 探不通 Docker → 起不来。
2. `exec.host` 与 `sandbox.mode` 的一致性校验已有（host=sandbox 而 mode=off 即失败），确认改完仍成立。
3. **测试侧**：`@SpringBootTest` 里凡是没有 Docker 或用例不需要沙箱的，显式覆盖
   `claw4j.tools.sandbox.mode=off`（不是改默认值），跑全量看有没有把"默认 off"写成断言的地方。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 默认 profile 绑完 `sandbox.mode` 是 `all` | `ConfigDefaultsTest#sandboxOnByDefault` | 现在是 `off`；写 `on` 会绑定期失败（合法值只有 off / non-main / all） | ✅ |
| 两条装配用例能显式关掉沙箱 | 并入「缺口」——`ApplicationAssemblyTest` 与 `ToolProfileMatrixTest` 里各有一行 `sandbox.mode=off`，那是实际用法，没单独立一条 | —— | ⏳ |
| `ssh` 后端仍然拒绝启动（不因为默认改了而放宽） | 并入「缺口」——这条由库里已有的装配校验兜着，本仓没有对应测试类 | —— | ⏳ |

复核：待跑

## 缺口

- **实机没验过"没有 Docker 的机器起不来"**：本机有 Docker（29.9.2），造不出那个现场。判据靠
  装配期探测的用例（已有）加代码路径，验收时用容器 `--network none` 之类的手段另找办法。
- **每条命令进容器会慢一截**：没有量化过。要量化得跑一组对比，本票不假装有数。
- **`workspace-access` 目前不生效**（`ro` / `rw` / `none` 都由库决定，只支持读写）：配置项留着但
  启动日志会说明。本票不动它，但默认 `ro` 与"不生效"并存这件事，值得单独一张票。
- **`ssh` 后端那条没有测试类**：它由库里的装配校验兜着（配了未实现的后端即失败），本仓没写对应用例，属于缺口不是已完成。
