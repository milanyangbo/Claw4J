# ADR-0074：答复拆不开时，那是"格式不对"，不是"没人答"

**日期**：2026-12-04
**状态**：accepted

## 背景

`AskUserQuestionTool` 一次可以问 1–4 题。多题的答复要"按顺序分行"，判断在
`PendingQuestions#parse`：行数对不上就返回 `null`，然后

```java
pending.settle(Outcome.noAnswer());   // 按"没人回答"继续
return true;                          // 控制器把 true 翻成 204
```

两处后果，2026-12-04 抓包抓到的（`/tmp/probe/dumps`，p2 与 p7）：

1. **模型看到的与事实不符**。它收到 `{"status":"no_answer","note":"没人回答这个问题…"}`，
   于是"按自己的判断继续"——而实际上有人答了，只是格式没拆开。这会让人以为模型不听话。
2. **调用方看不出区别**。`POST /api/chat/answer` 回 `204`，语义是"收下了"；它无法区分
   "当成答案用了"和"当成没答放了"。

## 对照

Spring AI 没有"提问/回答"这层抽象（提问是本仓库自己的 `QuestionGate`），所以只借它**处理失败的方式**：

- `ToolExecutionExceptionProcessor#process` 返回 `String`，`DefaultToolExecutionExceptionProcessor`
  的 `DEFAULT_ALWAYS_THROW = false`（`javap -constants` 读出来的）——**工具出错默认不抛给调用方，
  而是变成一条工具结果回给模型，让模型自己纠正**。本仓库的 `AskUserTool#reject` 已经是这个形状
  （"形状不对时回给模型的一句话。不抛异常：一抛这一轮就断了"），只是"答复拆不开"这条没走它。

HTTP 状态语义归 Spring Framework：`ProblemDetail`（RFC 9457）。"读得懂但语义不合法"用 422；
400 留给"请求体本身不合法"（`InvalidRequestException` 已有）。

**不照 OpenClaw 的 `answers: {id: [values]}` 结构**：那是它对 UI 的形状（逐题步骤条、按 id 回填），
本轮不引入——引入就是改问题清单与答复两端的契约，属于另一件事。理由与去向写在「不做什么」。

## 裁决

### 一、`no_answer` 只表示"没人答"

`Outcome.Status` 增加 `INVALID`，带一句 `note`（期望几题、实收几段、该怎么答）。
`NO_ANSWER` 退回它本来的含义：**超时或被中止**。

### 二、`answer()` 由布尔改三态

```java
record AnswerResult(Verdict verdict, String note) {
    enum Verdict { ACCEPTED, MALFORMED, NOT_WAITING }
}
```

`NOT_WAITING` 合并现在的两种 `false`（没人在等、答复的人不是提问的人）——对外都是"这句不是答案"，
不区分是为了不泄露"这里有人在等，但不是你能答的"。

### 三、HTTP：拆不开回 422 + `ProblemDetail`

- `ACCEPTED` → `204`（与改前一致）；
- `MALFORMED` → `422`，`ProblemDetail` 的 `detail` 是那句 `note`；
- `NOT_WAITING` → `409`（与改前一致）。

### 四、IM：回一句提示，但**不当新的一轮**

飞书 / 钉钉 / 企微 / Slack 走 `InboundDispatcher#answersPendingQuestion`。拆不开时：

- 回一句"这轮有 N 个问题，答复只拆出 M 段，请按顺序分行回答"；
- 仍然 `consumed = true`：那句话已经被这一轮吃掉了，再当新消息问一遍模型，等于把同一句
  拿去答非所问。

### 五、工具结果里给 `status: "invalid"`

沿用 `AskUserTool#reject` 已有的形状（`{"status":"invalid","note":…}`），不新造状态名；
模型据此可以"把问题合成一两个再问一次"或直接按判断继续。

## 代价

- `QuestionGate` 是 core 的端口，`answer()` 签名变更要同步三处实现（`PendingQuestions`、
  `QuestionGate.unsupported()` 的匿名类）与两个调用方（`HttpChatController`、`InboundDispatcher`）；
- `Outcome` 多一个字段（`note`），`AskUserTool#render` 多一个分支；
- 一条既有用例的断言要改：`multiQuestionNeedsOneLinePerQuestion` 原本断言 `NO_ANSWER`，
  现在断言 `INVALID`——**这条改动本身就是"行为变了"的记录**，不是为了让测试变绿。

## 不做什么

- **不引入 `answers: {id: [values]}`**（OpenClaw 的形状）：那会同时改 `/questions` 与 `/answer`
  两端的契约，还要页面卡片配合。本轮只修"错被当成没答"这件事。真要做，另开一张票，
  并在票面写明"对齐 OpenClaw，不是 Spring AI"。
- **不把问题条数从 1–4 收到 1–3**：那是 OpenClaw 的限制，与本缺陷无关。
- **不加"创建周期作业必须先用提问工具确认"**：用户 2026-12-04 裁决不加；且 Spring AI 与
  OpenClaw 都没有这条规则（OpenClaw 反而写明 `ask_user` "不是例行确认"）。

## 退场条件

若将来引入按 id 回填的结构化答复，"拆不开"这个状态在新形状下不会再出现，
`MALFORMED` 与 `Outcome.INVALID` 一并删除，本 ADR 标注 superseded。
