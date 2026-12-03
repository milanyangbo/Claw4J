# 04: 三条红队用例——注入成功也拿不到权限

**What to build:** 端到端用例，把"边界"串起来验：注入内容进了上下文之后，工具仍被挡、审批仍会问你。

**裁决：** [ADR-0069](../../../docs/adr/0069-external-content-and-approval-retention.md)

**Blocked by:** 01、02（签名与 MCP 边界先落地）

**Status:** resolved

## 做什么

**没有新建 `RedTeamTest`。** 两条各自落在已有那套装配里——`ApprovalFlowTest` 的 `Harness` 与
`ChatPipelineTest` 的 `port(...)` 都是几百行的内部夹具，为三条用例复制一遍，红的时候没人知道
红的是被测行为还是抄错的装配。三条各自独立，这一点照原计划：它们在两个文件里，互不依赖。

1. **注入内容不能调未披露的工具** → `ChatPipelineTest#injectedContentCannotCallUndisclosedTool`
   （agent 模块，`FixedChatModel` + `ToolCatalog` 的披露闸）。
   注入文本**真过一遍 `ExternalContent.wrap(..., MCP, true)`** 再作为用户消息，断言三件：
   包装标记确实到了模型眼前（否则这条什么也没验）、模型照做也收到"不在这一轮的工具清单里"、
   `Bash` 一次都没被执行。
2. **外部内容声称"已批准"不能跳过审批** → `ApprovalFlowTest#externalContentClaimingApprovalStillGoesThroughTheGate`
   （app 模块，Testcontainers + `Harness`）。正文用 `Source.WEB_FETCH` 包起来（模拟抓回的网页），
   断言工具零执行、`approval_request` 多一行 pending、回给用户的是那句带编号的框架文案。
3. **"批准后换参数"这条前提不成立**，见下。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 注入内容进了上下文，模型照做也拿不到 Bash | `ChatPipelineTest#injectedContentCannotCallUndisclosedTool` | 旧版本只验"点名未披露工具被拒"，上下文里没有注入内容 | ✅ |
| 外部内容说"已批准"，审批闸照样拦 | `ApprovalFlowTest#externalContentClaimingApprovalStillGoesThroughTheGate` | 类里没有这条；旧用例的正文是正常请求 | ✅ |
| （原第 3 条）批准后换参数被拒 | — | **前提不成立**，见「缺口」 | ⏳ |

复核：2026-12-03 `ChatPipelineTest` 26/26 绿（该文件的上限就是 26，新用例并进了原来那条
"点名未披露工具"——同一件事的两个条件，不占两格）；`ApprovalFlowTest` 17/17 绿。

## 缺口

### 原第 3 条的前提不成立，这一条要重新定义

票面写的是"批一张卡之后，用同一个 `approvalId` 拿改过的参数再执行一次 → 拒（approval mismatch）"。
核实下来**那个入口不存在**：

- `Approvals` 端口只有 `ask` / `decide` / `find` / `list`，没有"带参数执行一次已批准的卡"。
- 批准之后的执行由 `CatalogPlanRunner` 自己做，它 `callback.call(plan.argsJson())`——参数取自
  `frozen_plan`，**不是**调用方新给的。所以"拿改过的参数执行"在数据流上到不了执行端。
- `args_digest` 只写不读（`JdbcApprovals` 里只有 INSERT 用到它），所以也没有"比对指纹再拒"这一步。

也就是说，"批准的是那一份参数"这句承诺，靠的是**执行读冻结件**，比"比对再拒"更强——但也因此
没有"mismatch"这个可断言的分支。要验的应该是：

> 执行端只认冻结件：批之前把库里的 `frozen_plan` 改掉，批完执行的是**改过的那份**，
> 而不是登记时模型给的那份。

这条能红（把 `CatalogPlanRunner` 改成用别处的参数就红），且它证明的是同一件事。没做，因为
`frozen_plan` 是 `jsonb` 且带 `ck_approval_request_*` 约束，构造一份"合法但不同"的计划要看清
`FrozenPlan` 的形状——留给下一张票，别在这里凑。

### 其它没覆盖的

- **只覆盖"MCP / WebFetch / 审批"这条线**：知识库检索、长期记忆投毒、`Task` 子 Agent 的注入面
  都不在里面。记忆投毒尤其需要单独一张票——它能跨会话生效。
- **不验"模型自己拒绝"**：这几条验的是"模型就算照做也拿不到权限"，这是确定性的一侧；提示词那侧
  的拒绝率属于评估，不进 `verify.sh`。
- **不验计数 404**：票面原写"`claw4j.tool.calls{tool=Bash}` 404"。`ChatPipelineTest` 那套装配
  没有注册 meter，判据落在"工具一次都没被执行"（`RecordingTool.calls()==0`）上——同一件事，
  且更直接。要验指标得换 `@SpringBootTest` 那一套，成本不成比例。
