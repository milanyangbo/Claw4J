# 工具检索评测

回答一个问题：**同一句人话，索引的前 k 名里有没有那个工具。**

不回答"模型拿到候选后选不选对"——那一层在 `eval/tools/bfcl/`（用 BFCL 的题库与判据、要真模型、
要花钱），见那份 README。

## 两条路

| | 谁算 | 怎么跑 | 用在哪 |
| --- | --- | --- | --- |
| **权威口径** | `ir_measures`（TREC 标准实现） | `./eval/tools/retrieval/run.sh` | 对外说数、跟公开结果对齐、钉基线 |
| 快速反馈 | Java 的 `ToolRetrievalEval` | `./mvnw -o -Peval -pl claw4j-eval -am test -Dtest=ToolRetrievalSnapshotTest` | 改索引时先看一眼，不装 Python |

两条路的分母是同一批题（`no-search` 那 10 道已撤，不进 qrels）；现在是 88 题、58 个工具。
判回归只认第三方那一列；自研那个数只用来"改索引时先看一眼"。

## 跑

```bash
./eval/tools/retrieval/run.sh                        # 导出 + 算分，全部档位
./eval/tools/retrieval/run.sh --configs hybrid-0.5   # 只跑一档
./eval/tools/retrieval/run.sh --from-report          # 不重跑导出，只按当前门槛重算
./eval/tools/retrieval/run.sh --cross-check          # 加做两套指标的一致性校验
./eval/tools/retrieval/run.sh --update-baseline      # 确认改好了，把分数钉成新基线
```

- 只有一条环境变量：`QWEN_API_KEY`（hybrid 三档要真 embedding）。没有 judge、不花钱。
- 退出码：`0` 达标（绝对门与回归门都过）；`1` 有不达标或回归项；`2` 环境没搭起来
  （缺 key / 缺依赖 / 缺基线）。
- 产物在 `reports/`，不入库；`baseline.json` 入库——一个是产物，一个是标准。
- 档位现在是四档：`lucene`、`hybrid-1.0`、`hybrid-0.5`、`hybrid-0.0`。旧的 `regex` / `vector`
  已删；`reports/` 里若还留着 `regex.run`，`run_ir.py` 会打印一行"跳过已退役档位的旧 .run"再继续。
- `zh-description` 两路都吃译文，默认开。

## 产物

| 文件 | 谁写 | 内容 |
| --- | --- | --- |
| `reports/qrels.txt` | Java `ToolRetrievalExportTest` | `<qid> 0 <tool> 1`，每题一个 gold |
| `reports/<config>.run` | 同上 | TREC run：`qid Q0 docno rank score runid`，rank 就是检索给的顺序 |
| `reports/categories.txt` | 同上 | `qid<TAB>category`，一行一题——报告「按分类」那一节的唯一数据源 |
| `reports/catalogue.txt` | 同上 | 一行一个工具名，就是这一轮索引里那些；排障时看"某个工具装上了没" |
| `reports/score.json` | `run_ir.py` | 机器读的分数 |
| `reports/report.md` | `run_ir.py` | 人读的报告：测了什么 / 指标怎么读 / 每档配置 / 按分类 / 怎么算达标 / 已知噪声 |
| `baseline.json` | `run_ir.py --update-baseline` | 上次被接受的版本 |

## 列

| 列 | 意思 |
| --- | --- |
| `R@k` | 前 k 名里有 gold 工具的比例。**每题只标一个 gold**，所以与"命中任一"等价 |
| `RR` | 第一个 gold 名次的倒数均值（= MRR）；没命中记 0 |
| `nDCG@10` | 与 ToolRet（ACL 2025）同口径，方便跟公开数字对话 |

**加多 gold 的题之前注意**：`ir_measures` 的 `R@k` 是"覆盖比例"，Java 那套是"命中任一"。
现在每题一个 gold 所以等价；一加多 gold，两边就会分道扬镳，到时要选一个口径并改另一边的注释。

## 门槛：两根，管两件不同的事

| 门 | 回答什么 | 现在的线 |
| --- | --- | --- |
| **绝对门** | 够不够好 | `R@5 ≥ 0.80`（判生产默认那一档） |
| **回归门** | 有没有变差 | 不低于 `baseline.json` 减 `TOLERANCE`（0.05 ≈ 四道题，分母 88） |

只用回归门等于拿「上次自己的分数」当合格线，所以必须有绝对门；报告顶部因此有一张
`| 指标 | 当前 | 合格线 | 口径 | 结论 |` 表。

`R@5` 0.80 = 五题漏一题。工具检索没有公认榜单，这条线按"用户可感知的错误频率"定，
候选池变大时它被动变严，不跟着工具数动。要改，改 `run_ir.py` 的 `GATE_R5` 并写清新依据。

质量线判的是生产实际在用的那一档（`run_ir.py` 的 `GATE_PRIMARY`，与 `application.yml` 的
`index` 同为 `hybrid-0.5`）。`lucene` / `hybrid-1.0` / `hybrid-0.0` 只在总表里作对照，不参与判定
（`hybrid-1.0` 与 `lucene` 逐格相同，两个都留着是为了让"融合层没写错"这条自检看得见）。

`R@1` / `RR` / `nDCG@10` 列作诊断项（`—`）：前五里有对的工具，模型还能自己挑，排得靠后
不构成功能缺失。也不设第三层「分档（差／良／好）」——这边全是确定性指标，分档只会把当前噪声
固化成标准。

## 当前的基线（58 个工具、88 条题、11 个分类）

```
配置                  R@1      R@3      R@5       RR  nDCG@10
hybrid-0.5        0.568    0.750    0.852    0.676    0.720
hybrid-0.0        0.580    0.795    0.818    0.678    0.714
lucene            0.534    0.716    0.761    0.624    0.658
hybrid-1.0        0.534    0.716    0.761    0.624    0.658
```

按分类看 `R@5`：

```
分类                lucene  hybrid-0.5  hybrid-0.0
base               0.700       0.500       0.500
business           0.636       0.818       0.864
zh-en              0.800       0.800       0.600
weather            0.500       1.000       1.000
media              1.000       1.000       1.000
food               1.000       1.000       1.000
culture            0.600       1.000       1.000
money              1.000       1.000       1.000
health             0.667       1.000       1.000
books              0.750       1.000       1.000
travel             1.000       1.000       1.000
```

最近一次跑出来是 `hybrid-0.5` **0.841**，比基线低 0.011（1 道题），在回归门容差内，退出码 `0`。
`base` 是全表最弱的一档（0.500）。

**跨版本不可比**：工具数、题库、分类任何一项变了，分数就是换了把尺子量。要跟旧数比，
先确认这三项没变。

## 只认 `R@5`

`R@1` / `R@3` / `RR` / `nDCG@10` 会漂，`R@5` 不会。两个来源：

1. **近分并列**：`intent` / `list_schedules` / `Task` / `recall_session` 这一簇工具的向量几乎
   同一个点，而框架的 `VectorToolIndex` 用 `ORDER BY embedding <=> ?` 取 top-k，没有 tie-breaker，
   PostgreSQL 对等值行不保证顺序。相邻名次互换，`R@5` 的集合不变。
2. **每轮重新翻译**：评测每次起新容器，`claw4j_tool.tool_description` 是空的，译文要重算，
   措辞不同 → 两路的输入文本都不同。译文已落表，但只在同一个库里有效。

所以能比的是 `R@5` 的 0.05 量级（一道题 2 个点），不是逐格。要修第 1 条只有自己实现向量检索、
在 `ORDER BY` 后面加 `, tool_name`——为一个第 2 位小数的抖动改掉框架实现，不划算。

## 一致性自检

`--cross-check` 用 Java 那套公式重算 `R@5` / `RR`，与 `ir_measures` 逐档比，差 > 1e-9 就打印
两边数字并退出 1。两套实现对不上时，第一个问题是"信谁"——这条把它变成当场可见的报错。

## 不在本评测里的东西

- **规则层**（`claw4j.advisor.tool-search.rules`）：人写的"这句正则 → 这几个工具"断言，
  评测集里没有对应 gold，量不出分。它的判据是行为用例
  （`ModelAndToolSelectionTest#rulePutsItsToolFirst` / `#rulesStayOutOfTheWay`）。默认空，
  开着也不污染本页基线。
- **"这一轮该不该检索"**：归 `eval/tools/bfcl/` 的 `irrelevance` 档（240 题、判模型该不该调）。
  检索层不再重复一个更弱的版本。
- **"我们的候选 + 我们的模型"**：没有对应目录。要量准它，缺的是一份我们自己的标注
  （哪些题我们真能做、该调哪个工具），没有标注之前不建这个目录。
