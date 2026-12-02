# 07: 提示词存档与文件写入默认开

**What to build:** `claw4j.prompt-archive.enabled` 与 `claw4j.tools.files.write-enabled` 默认 `true`。
前者意味着整份提示词（含业务正文）默认落表，后者意味着模型默认能改工作区。

**裁决：** [ADR-0067](../../../docs/adr/0067-defaults-all-on.md)（覆盖 ADR-0063 裁决 3 的"默认关"）

**Blocked by:** —

**Status:** resolved

## 做什么

1. `application.yml` 两个键改默认 `true`，注释写清代价：
   - 存档：表里是业务正文，不合规的部署显式关；保留期 30 天 / 10 万行不变。
   - 写文件：路径仍限制在 `claw4j.tools.files.directory` 内（`..` 与软链接跳出去会被拒），
     但**目录内**的覆盖与删除不受限。
2. `README.md` 的合规段落（讲到观测内容捕获的那一节）加一句：存档默认开、内容默认落库。
3. `application-local.yml.example` 与本地实配里若显式写了这两项，删掉（与默认值一致即为噪音）。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 默认 profile 绑完 `prompt-archive.enabled` 为真 | `ConfigDefaultsTest#promptArchiveOnByDefault` | 现在是 false | ✅ |
| 默认 profile 绑完 `files.write-enabled` 为真 | `ConfigDefaultsTest#fileWriteOnByDefault` | 现在是 false | ✅ |
| 存档开关仍能被关掉 | 并入「缺口」——开关是 `${CLAW4J_PROMPT_ARCHIVE_ENABLED:true}`，覆盖语义由 Spring 占位符保证，没单独写用例 | —— | ⏳ |

复核：待跑

## 缺口

- **存档依赖库表**：在没跑迁移的库上会失败，由 ADR-0066 票 03 的探表在启动期拦住（`prompt_archive`
  在那张清单里）。本票不重复做。
- **写文件不校验内容**：`Write` 能覆盖工作区里任何文件，包括 `.env`。要不要把 `.env` / `.git` 这类
  路径做成保留名，是另一张票的事。
- **没单独写"关掉存档"的用例**：开关是 `${CLAW4J_PROMPT_ARCHIVE_ENABLED:true}`，覆盖语义由 Spring 占位符保证；`ApplicationAssemblyTest` 里已有实际关掉它的用法。
