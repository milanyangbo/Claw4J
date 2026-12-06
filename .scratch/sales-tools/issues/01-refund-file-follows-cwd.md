# 01 `refundStatusBreakdown` 读文件按 cwd 解析，换个启动目录就"没有数据"

**Status:** draft

**裁决来源：** 2026-12-06 用户同意开票。触发证据来自 agent 评测：
`status-breakdown` 一题连续几轮 rubric 为 0，模型在回答里明确报"工具拼的路径多了一层 `examples/`"。

**无需 ADR（按 B 落地时）：** 只改示例模块的一个配置项与"路径从哪来"，工具名、返回形状、
审计口径都不变。**若拍 C**（新增 workspace 根这种前缀级配置），那是另一处对外契约，要另开 ADR。

## 问题

```java
/** 演示用的明细文件。相对路径按启动目录解析（从仓库根起）。 */
public static final Path DEFAULT_FILE = Path.of("examples/demo/reconcile/refunds-2026-11.csv");
```

装配处写死 `new RefundTools(null)`（`SalesExampleAutoConfiguration`），**没有配置项**，
于是路径只能由进程 cwd 决定：

| 启动方式 | cwd | 解析成 | 结果 |
| --- | --- | --- | --- |
| `start_app.sh`（先 `cd` 到仓库根） | 仓库根 | `examples/demo/reconcile/refunds-2026-11.csv` | 读到 |
| `mvn -pl claw4j-eval test`（surefire） | 模块目录 | `claw4j-eval/examples/demo/reconcile/refunds-2026-11.csv` | 读不到 |

`mvn -pl <模块>` 时 cwd 是模块目录这件事本身没错，错的是一份"数据在哪"的知识被编码进了
**进程启动位置**。它是本仓库唯一一处这么干的工具：`SalesTools` 只接执行器，不读文件。

失败形态是这条缺陷最坏的地方：`readRefunds()` 捕获 `IOException` 之后返回一句
"读不到退款明细文件，先确认路径"，而不是抛。模型拿到这句话，会当成**数据不存在**，
接着换路子（写脚本、`Bash` 自己数），于是一轮里多出几次无用调用，最后交一份"得由工具所有者来改"。
从外面看是模型绕路，从这里看是工具在撒谎。

## 三个选项，代价不同

| 路线 | 做法 | 代价 |
| --- | --- | --- |
| A | 保留相对路径，加 `claw4j.example.sales.refund-file`，**缺省仍是相对路径** | 与本问题同形：不配时照样按 cwd 猜，只是多了一个"可以配对的键"。等于没修 |
| B | 加 `claw4j.example.sales.refund-file`，**无缺省**，没配就启动失败并点名该键 | 示例模块从"开箱即用"变成"必须配一行"；README 的快速开始与 `start_app.sh` 要跟着加。符合仓库「宁可起不来，也不要看起来在跑」 |
| C | 按 workspace 根解析：加一个 workspace 根配置，`refund-file` 相对它 | 要新增一个前缀级别的键（`claw4j.tools.exec` 段现在没有 workspace 根）；换来"配一次，所有示例工具共用" |

**本票不自己拍。** 倾向 B：它是唯一让"配错/没配"在启动时被看见的方案，代价是示例不如以前省事；
C 更通用但要动一个现在不存在的键，属于另一个决定。

## 做什么（按 B 写；若拍 C，本节的第 2 条替换掉）

1. `SalesProperties` 加 `refundFile`（`String` 接、绑定期解析成 `Path`），无缺省值。
2. `SalesExampleAutoConfiguration` 把 `new RefundTools(null)` 换成从属性取的 `Path`；
   `RefundTools` 的构造参数保持可空语义的删除——**去掉 `DEFAULT_FILE` 这个常量**，
   让"用哪个文件"只有一个来源。
3. `refund-file` 没配时启动失败，消息点名 `claw4j.example.sales.refund-file` 与"该填仓库里
   `refunds-2026-11.csv` 的绝对路径"。
4. 文件不存在时**仍然返回那句话**（演示工具不该因为一次读失败就把整轮打断），
   但启动期先探一次：路径不存在就启动失败——这是把"读不到"从运行期挪到启动期。

## 不做什么

- 不抽 `RefundSource` 接口（理由见 `spec.md`）。
- 不动 `SalesTools`：它不读文件，与本问题无关。
- 不改评测侧的备份/还原范围：本轮用户已明确不扩。

## TDD 用例清单

| 判什么行为 | 用例 | 先红的样子 |
| --- | --- | --- |
| 从模块目录启动时，工具读到的是同一份明细 | `RefundToolsTest#readsTheConfiguredFileFromAnyWorkingDirectory` | 返回"读不到" |
| 没配 `refund-file` → 启动失败并点名该键 | `SalesExampleAutoConfigurationTest#missingRefundFileFailsAtStartup` | 启动成功，运行期才读不到 |
| 配了不存在的路径 → 启动失败（不是等模型来调才发现） | 同上：`nonexistentRefundFileFailsAtStartup` | 启动成功 |
| 分组结果与文件一致（条数、金额） | `RefundToolsTest#groupsByStatusAsWrittenInTheFile` | 无（回归保护） |

## 先红的样子怎么造

第 1 条用 `@TempDir` 造一份两行的明细，把 `refund-file` 指过去，再把 `user.dir` 之外的路径
（绝对路径）交给工具：当前实现忽略配置、按 cwd 找 `examples/...`，断言必红。第 2、3 条用
`ApplicationContextRunner` 不配键，当前能起，`hasFailed()` 断言必红。

## 验收

1. `./scripts/verify.sh` 绿；
2. `mvn -pl claw4j-example-sales test` 从模块目录跑，工具能读到明细（这就是评测里红掉的那条路）；
3. 演示实例（`start_app.sh`，仓库根）行为不变：`status-breakdown` 返回状态分组表；
4. `application.yml` 与 README 里各有一处说明这个键，值填的是仓库内绝对路径或明确的相对路径。
