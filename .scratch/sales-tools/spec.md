# 示例工具读文件不跟随启动目录

Status: draft

| 票 | 问题 | 落点 | 状态 |
| --- | --- | --- | --- |
| 01 | `refundStatusBreakdown` 在非仓库根启动时永远读不到明细文件，且失败只体现为一句"读不到" | 给 `RefundTools` 一个显式路径配置，或按 workspace 根解析 | draft |

## 为什么

评测里 `status-breakdown` 一题连续几轮拿不到分，查下来不是模型的问题：它调了三次
`refundStatusBreakdown`，工具每次都返回"读不到退款明细文件"。路径是
`examples/demo/reconcile/refunds-2026-11.csv`——**相对路径，按进程 cwd 解析**。演示实例从仓库根启动
（`start_app.sh` 会先 `cd` 到根），能读；Maven surefire 的 cwd 是模块目录，解析成
`claw4j-eval/examples/demo/reconcile/...`，那文件不存在。

这条缺陷的形状比"一题拿不到分"更值得记：**它不报错，只是让工具答"没有数据"**。模型拿到的是
一句与事实不符的说明，接着就会自己找路（写脚本、跑 Bash），把一轮的正确性也带走。

## 不做什么

- **不抽 `RefundSource` 接口**：只有一个实现，多一层没人换的抽象只是多一处要读的代码。
  这条理由在 `RefundTools` 的类注释里已经写过，仍然成立。
- **不改演示数据集的位置**：数据在 `examples/demo/reconcile/` 是给所有示例共用的，为适配某个
  启动目录去搬它，会让别的示例跟着改。

## 怎么验

1. 从模块目录启动时也能读到同一份明细（`mvn -pl claw4j-example-sales test` 里能直接断言）；
2. 配错或没配时**启动失败并点名配置键**，不是运行期返回"读不到"；
3. 演示实例从仓库根启动的行为不变。
