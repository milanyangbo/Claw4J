---
name: reconcile-triage
description: 对账差异排查：客户的账与系统里的数对不上时用它。它按财务口径把退款明细汇总成对账表，客户把对账单退回来时还能逐单比对两个文件、把差异归到具体单号上。用户问「对账差了几单」「为什么少了几笔」「客户说我们多算了」时用它。
---

# 对账差异排查

## 开工顺序

这件事是五步：比对 → 归因 → 问清口径 → 出说明 → 登记台账。**先把这五步写进 `TodoWrite`
再动手**，做完一步更新一次——中途会停下来问人、等审批，不落成清单的话，回来时容易重做
已经做完的步骤。

## 这一步解决什么

"差了几单"是个**口径问题**，不是算术问题：同一批数据，一方把某个状态算进来、另一方不算，
数就对不上。所以这件事分两半——

- **事实**：库里到底有几个状态、各多少条、各多少钱。用工具 `refundStatusBreakdown` 拿，别自己数。
- **口径**：这次对账**算哪些状态**。写在下面这个脚本里，改它就是改口径。

## 数据在哪

- **我方明细**：`/workspace/demo/reconcile/refunds-<月份>.csv`，按月导出的
  退款明细，一行一单。**这就是我方唯一的数据源**：工具只有一个按状态汇总的 `refundStatusBreakdown`，
  没有"按单号查一笔退款"的工具，也不用去工具目录里检索——检索不到。
- **客户的对账单**：客户自己出的，同样这几列，`customer-recon-<月份>.csv`。
- **状态是什么意思**：`refunded` 是钱已退；`red-flushed` 是票已冲红、钱还没退
  （`knowledge/refund-process.md`：已开票的单子先冲红再退款）。所以"这单到底退没退"看状态，
  不要靠再查一次明细来确认。

## 怎么跑

脚本在技能目录的 `scripts/` 下。技能工具返回的第一行 `Base directory for this skill:` 是**本机路径**；
命令跑在隔离容器里时，工作区挂在容器的 `/workspace`，所以要把那个前缀换掉：

| 本机路径 | 容器里 |
| --- | --- |
| `<Base directory>/scripts/reconcile.py` | `/workspace/skills/reconcile-triage/scripts/reconcile.py` |
| `examples/demo/reconcile/…` | `/workspace/demo/reconcile/…` |

命令跑在容器里时，写成一条：

```bash
python3 /workspace/skills/reconcile-triage/scripts/reconcile.py --file /workspace/demo/reconcile/refunds-2026-11.csv
```

**一条命令写完，不要 `cd … && python3 …`**：多段写法带控制符，会被拦下来等审批，而且 `cd` 到本机目录
在容器里根本不成立。直接给脚本和文件的绝对路径。

只有明确知道命令跑在本机时，才用本机路径：

```bash
python3 examples/skills/reconcile-triage/scripts/reconcile.py --file examples/demo/reconcile/refunds-2026-11.csv
```

输出是一张按城市的表，末行合计。合计与工具报的 `refunded` 条数一致，说明口径没跑偏。

## 差异怎么归因

顺序别颠倒：

1. **先拿事实**（工具）：各状态多少条。两个状态的条数差，通常就是"差的那几单"。
2. **再出表**（脚本）：按当前口径汇总。
3. **对不上的部分，逐状态认领**：是"我少算了某个状态"，还是"对方多算了"。
   两种都对，取决于合同与财务口径——**这不是模型能定的**。
4. **凡是归因里要写「待确认」，先问再写**。口径属于业务判断，而"待确认"这三个字本身就是
   "我推不出来"的自认——那就不要把它写进结论、说明文件或台账再往下走，先问一句。
   问完再写，并把答案记进台账的 note。

### 客户把单子退回来时，异议是带结构的

- `/workspace/demo/reconcile/customer-recon-<月份>.csv` 的 **`claim` 列**：客户在**这一行上**的异议。
  它与我方的 `status` 并列，两者说的是同一件事的两个版本。
- `/workspace/demo/reconcile/customer-claims-<月份>.csv`：客户另附的异议清单，用来说明**我方有、他们
  账上没有**的那些单（对账单里没有对应行，异议只能落在这里）。

**`claim` 与我方 `status` 冲突时，结算规范里没有裁决依据**：`settlement.md` 只讲差异三来源，
`refund-process.md` 只讲"先冲红再退款"。谁对不是模型能判的——按上面第 4 条，先问按哪边记。

## 客户把对账单退回来：逐单比对

客户的账和我们的账放在两个文件里时，汇总对不上只是结果，要逐单看才知道差在哪。
`scripts/compare.py` 逐单查四件事，输出四段：

1. 我方有、客户没有的单号；
2. 客户有、我方没有的单号；
3. 同一个单号在一份里出现多次（重复行）；
4. 两边都有、但状态或金额不同。

```bash
python3 /workspace/skills/reconcile-triage/scripts/compare.py \
  --ours /workspace/demo/reconcile/refunds-2026-11.csv \
  --theirs /workspace/demo/reconcile/customer-recon-2026-11.csv
```

**不要用 `python3 -c "…"` 内联算这些**：它算出来的数与脚本对不上时，没人分得清是谁错了。
要改口径就改脚本本身。

**也不要拿 `awk` / `sed` 现算合计**：打出来的裸数字没有表头、没有口径、没有来源，
写进结论还得再核一遍。要合计就跑 `reconcile.py`，它输出带表头、按城市分列、末行合计
——这就是"有出处的数"。

**先自查再归因**：脚本算出的我方 `refunded` 合计，必须与工具 `refundStatusBreakdown` 报的一致。
对不上，说明统计漏了行，先把脚本修对，别拿着错的输出去跟客户解释。

差异归因按 `settlement.md`「对账」一节的三条来源走：退货冲减未同步、运费单列、折扣按实付入账。
规范只说"常见来源"，**这一单到底是哪种、认不认，属于业务判断**——查完规范还不够的，问人。

**客户的主张与我方记录冲突时，不要替客户认账、也不要替公司否认**：问清按哪边记，再登记。
谁对这件事，规范里没有裁决依据；写进台账的那个口径要是问出来的，不是推出来的。

## 登记台账

对账结论要进财务台账 `/workspace/demo/reconcile/ledger.csv`。**台账是共享的，改它要人批**——这一步会停下来
等批准，正常，别改用别的写法绕过去（覆盖整个文件、自己拼一行 `echo >>` 都算绕）。

```bash
bash /workspace/skills/reconcile-triage/scripts/register.sh \
  --ledger /workspace/demo/reconcile/ledger.csv \
  --month 2026-11 --diff-count 3 --diff-amount 1935.00 \
  --note "重复1条/漏记1条/口径1条"
```

`--note` 写差异的构成，一句话说清是哪几类，便于下个月的人核对。

**先查再说"已登记"这件事交给脚本**：同一个对账月份已经有行，`register.sh` 会拒绝并退 3
（消息里带出已有那一行）。看到这个退出码就不要换个写法再追加一次——那等于绕过共享约束。

## 产物写在哪、用什么写

- **路径一律写成容器内的绝对路径**，别用相对写法让模型自己拼前缀：客户说明是
  `/workspace/demo/reconcile/client-note-<对账月份>.md`（例如 `client-note-2026-11.md`），
  台账是 `/workspace/demo/reconcile/ledger.csv`，比对脚本产物一律落在同一个目录下。
- **写文件用 `Write`（改已有文件用 `Edit`）**，不要用 `cat >`、`tee`、`dd` 这类 shell 重定向：
  前者的边界与审计都按文件记，后者会把"写文件"藏进一条命令里，事后看不出写了哪个文件，
  而且每次都要多走一次审批。
- 这条对所有技能成立：只要产物是可枚举的文件，就把完整路径写进技能，而不是留给模型临场拼。


## 改口径

脚本里 `COUNTED_STATUSES` 就是口径。加一个状态、减一个状态，都在那一行。
**不要为了凑数字去改别的**（排序、金额格式、小数位）——那些改了对账表就与财务的模板不一致了。
