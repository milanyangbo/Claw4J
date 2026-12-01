# 票 07：审批文案里的外部输入要剥掉不可见字符

**Status:** resolved

**裁决来源：** 无需 ADR：防御性清洗，不改契约、不改表、不改通道 SDK。
（立论同 ADR-0053 与 `frozen_plan` 的"逐字符比"：执行侧要求逐字符一致，展示侧就不能有看不见的字符。）

## 一句话

审批卡片上给人看的那一行，必须**逐字符等于**将要执行的那一行。
现在参数摘要与拒绝理由都是原样拼进去的，而 bidi 控制符与零宽字符在屏幕上不可见——
审批人看到的顺序可以和真实字节的顺序不一样，而他还是会点"同意"。

## 事实

- `JdbcApprovals#summary` 只做 `PiiRedactor.mask` + 截断，**不处理控制符**。
  它产出 `args_summary`：落库、上卡片、被审批人当"我要批的是什么"读。
- `deniedText` / `deniedNote` 里的 `reason` 是审批人手输的，一样原样拼接。
- 三个具体字符：`U+202E`（RLO，把后面一段反向显示）、`U+2066`–`U+2069`（隔离符）、
  `U+200B`–`U+200F` / `U+FEFF`（零宽与方向标记）。这一类问题不新（Trojan Source，CVE-2021-42574），
  但它落在审批卡上时后果是"人看着 A 批了 B"，不是"源码混淆"。
- 现状**没有**任何一条用例喂过这类字符，所以它是绿的，而且是因为没人试。

## 方案

新建 `claw4j-agent/.../approval/Visible.java`（`final`，私有构造）：

```
static String of(String raw)   // 剥 Cc/Cf 类（保留的换行、制表压成单个空格），再 strip
```

判据（照 JDK 的 `Character.getType`）：丢弃 `CONTROL` / `FORMAT` / `SURROGATE` / `PRIVATE_USE` /
`UNASSIGNED` 类字符，`'\n' '\r' '\t'` 折成单个空格。**不做**同形字（homoglyph）归一——那是另一件事，
做了会让"这个工具名到底叫什么"对不上。

只在**两个外部输入**的拼接点用它：

| 位置 | 为什么 |
| --- | --- |
| `summary()`（→ `args_summary`） | 模型给的参数，上卡片、落库 |
| `deniedText` / `deniedNote` 的 `reason` | 审批人手输 |

**不做**：`executedNote` 里的 `result`（工具的真实输出，改了就不是"精确结果"了）、
`toolName`（我们自己注册的名字）、`ApprovalPendingStop#text` 的编号（自己生成的短码）——
对它们动手是无差别改字节，收益为零、模糊了"哪里是净化边界"。

## TDD 用例清单

| 判什么行为 | 用例名 | 先红的样子 |
| --- | --- | --- |
| 参数摘要里的 RLO 与零宽被剥掉 | `VisibleTest#formatCharactersNeverSurvive` ✅ | 不写 `Visible`，先让 `summary` 走一段 `PiiRedactor.mask` 原样返回，喂含 `U+202E` 的串 → 断言"不含"不成立，红 |
| 换行与制表折成单空格，不会把一行摘要撑成多行卡片 | `VisibleTest#lineBreaksCollapseIntoOneSpace` ✅ | 同上，喂 `"a\n\n\tb"` 期望 `"a b"`，现状得到 `"a\n\n\tb"` |
| 审批卡片上的摘要不含不可见字符（端到端，走真库） | `ApprovalFlowTest#anApprovalCardCarriesNoInvisibleCharacters` ✅ | 把 `summary()` 里的 `Visible.of(...)` 拿掉，这条红 |
| 拒绝理由里的零宽被剥掉 | `ApprovalFlowTest#aDenialReasonCarriesNoInvisibleCharacters` ✅ | 把 `deniedText` 里对 `reason` 的净化拿掉，这条红 |

复核：2026-12-01 `./mvnw -o clean verify` 全绿——1089 用例，失败 0 / 错误 0 / 跳过 0（原 1082 + 本票新增）。

## 缺口

- 只挡"看不见的字符"，**不挡**同形字（`а` 西里尔 а 冒充 `a`）、**不挡**超长参数把卡片撑爆
  （那条已由 `SUMMARY_LIMIT` 截断）。
- 不碰存储：`claw4j_run.approval_request` 里既有的行不回填。
- 通道侧（飞书/钉钉/企微的卡片渲染）是否还有自己的转义，不在本票范围；我们只管交出去的文本。

## 验收

- 上表四条按"先红的样子"各红一次，再回退到绿。
- `./mvnw -o clean verify` 全绿；`scripts/check-ticket-cases.sh` 通过。
