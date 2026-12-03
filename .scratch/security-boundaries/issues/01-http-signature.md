# 01: `/api/**` 上 HMAC 签名，缺密钥就起不来

**What to build:** 业务口的请求必须带 `(timestamp, signature)`，签名覆盖方法、路径、时间戳、用户与报文摘要；
时间窗 5 分钟。开关默认关；打开而没给密钥 → 启动失败。

**裁决：** [ADR-0068](../../../docs/adr/0068-http-entry-signature-and-elevated-audit.md)

**Blocked by:** —

**Status:** resolved

## 做什么

1. **新增配置**（放 channel 模块，与 `claw4j.channel.http.*` 同域）：
   `claw4j-channel/src/main/java/io/github/claw4j/channel/http/HttpSignatureProperties.java`
   - `enabled`（默认 `false`）、`secret`（默认空）、`maxSkew`（默认 `PT5M`）、
     `header`（默认 `X-Claw4j-Signature`）、`timestampHeader`（默认 `X-Claw4j-Timestamp`）。
   - 紧凑构造器里校验：`enabled && secret.isBlank()` → 抛 `IllegalStateException`，消息点名
     `CLAW4J_HTTP_SIGNATURE_SECRET`，并说明"空 key 也能算出签名，等于门开着"（照
     `DingtalkSignature` 的同一条理由）。

2. **新增过滤器**：`claw4j-app/src/main/java/io/github/claw4j/app/HttpSignatureFilter.java`
   - `OncePerRequestFilter`，`@Order(Ordered.HIGHEST_PRECEDENCE)`——必须早于
     `KnowledgeReadinessFilter`（那是 `+10`，会先回 503）。
   - 只拦 `/api/` 前缀；`/actuator/**` 与管理口不碰（它本来就只绑 127.0.0.1）。
   - 报文要先缓存再交给下游：包一层 `CachedBodyRequest`（`getInputStream` / `getReader` 从缓存读），
     否则控制器读到的是空 body。
   - 规范化串：`METHOD \n PATH \n TIMESTAMP \n USER \n sha256hex(BODY)`，其中 `USER` 取
     `X-Claw4j-User` 原值（缺失写空串）。用 `HmacSHA256` + Base64 输出，比较用 `MessageDigest.isEqual`。
   - 失败一律 401 + `{"error":"…"}`（与 `HttpChatController.ErrorResponse` 同形）；消息只说
     "签名缺失 / 时间戳超出窗口 / 签名对不上"，不回显期望值。

3. **配置**：`claw4j-app/src/main/resources/application.yml` 的 `claw4j.channel.http` 下加 `signature`
   一段，三条都用环境变量占位；注释写清"打开之后网关必须同步改，否则全部 401"。

4. **关闭时的可见性**：`enabled=false` 时启动打一条 WARN，写明"这个进程信任任何能到达端口的人"。
   只打一次（`@PostConstruct` 或过滤器初始化）。

## TDD 用例清单

| 判什么 | 用例 | 先红的样子 | 状态 |
| --- | --- | --- | --- |
| 正确签名放行，且下游还能读到报文 | `HttpSignatureFilterTest#acceptsCorrectlySignedRequest` | 类不存在 | ✅ |
| 报文被改一个字符 → 401 | `HttpSignatureFilterTest#rejectsTamperedBody` | 类不存在 | ✅ |
| 时间戳超出 5 分钟 → 401 | `HttpSignatureFilterTest#rejectsStaleTimestamp` | 类不存在 | ✅ |
| 用 u1 签的串发给 u2 → 401 | `HttpSignatureFilterTest#rejectsSignatureMadeForAnotherUser` | 类不存在（这一条守的是"USER 必须在串里"） | ✅ |
| 缺头 → 401 | `HttpSignatureFilterTest#rejectsMissingHeaders` | 类不存在 | ✅ |
| 开开关但密钥空 → 构造即失败 | `HttpSignaturePropertiesTest#refusesToStartWhenEnabledWithoutSecret` | 类不存在 | ✅ |
| 窗口配成 0 或负 → 拒绝启动 | `HttpSignaturePropertiesTest#refusesNonPositiveWindow` | 类不存在 | ✅ |
| 非 `/api/**` 不拦（探针不要密钥） | `HttpSignatureFilterTest#leavesNonApiPathsAlone` | 类不存在 | ✅ |
| `GET` 也要签 | `HttpSignatureFilterTest#signsReadEndpointsToo` | 类不存在 | ✅ |
| 开关关着整条直通 | `HttpSignatureFilterTest#disabledFilterLetsEverythingThrough` | 类不存在 | ✅ |
| **配置真能读进来**（见下） | `HttpSignaturePropertiesTest#bindsFromAPropertiesSource` | 不标 `@ConstructorBinding` 时绑定直接失败 | ✅ |

复核：2026-12-03 `./mvnw -o -pl claw4j-app,claw4j-channel -am test -Dtest='HttpSignatureFilterTest,HttpSignaturePropertiesTest'`
9/9 与 5/5 绿。绑定的那条做过反例：去掉 `@ConstructorBinding` 后 `bindsFromAPropertiesSource`
当场失败（`这段配置绑不上：说明绑定层根本没走构造器`），加回来才绿。

## 验收（实机）

2026-12-03 起实例（`local` + `CLAW4J_HTTP_SIGNATURE_ENABLED=true`，密钥走环境变量），
现场在 `docs/acceptance/2026-12-03/http-signature/`（`app.log`、`sign.py`、`verify.py`、`results.txt`）：

| 情形 | 结果 |
| --- | --- |
| 正确签名 | **200**，真模型回答（"退货期限分两种口径…"） |
| 报文把"退货"改成"退款" | **401** `签名对不上` |
| 签给 u1、报成 u2 | **401** `签名对不上` |
| 时间戳超窗 6 分钟 | **401** `时间戳超出窗口（5 分钟），检查两端时钟` |
| 两个头都不带 | **401** `缺少签名头 X-Claw4j-Timestamp / X-Claw4j-Signature` |

开关打开后启动日志里那条"这个进程信任任何能到达端口的人"不再出现（0 次），
说明配置真的读进来了。

## 缺口

- **重放窗口没堵**：5 分钟内截获的 `(timestamp, signature)` 可配同路径任意报文重放。补 nonce 要共享存储，
  本票不做，写在 ADR-0068 的代价里。
- **密钥轮换**：单密钥，换的时候窗口内的请求全失败。双密钥并存留到下一版。
- **示例不给 curl 签名脚本**：README 只加了一句指针与签名串的形状；可跑的脚本在验收现场
  （`docs/acceptance/2026-12-03/http-signature/sign.py`），按约定那里不入库。
- **`max-skew` 的位数判据是猜的**：10 位及以下按秒、其余按毫秒。仓库里 `DingtalkSignature` 也是这么认的，
  但这是"两种都认"的经验规则，不是规范。

## 实机抓到的一个绑定坑（单测测不出，已补用例）

第一次起实例时打开开关，日志却打"`enabled=false`"——`HttpSignatureProperties` 这个 record 有两个构造器
（紧凑的与无参的），不标 `@ConstructorBinding` 时绑定层退回无参构造，**整段配置一个字段都没读进来**，
症状是"开关打开了、行为还是关着"，且不报错。

单测直接 `new` 这个类，所以全绿也发现不了；补了 `bindsFromAPropertiesSource` 走 `Binder`，并做过反例
（去掉注解即失败）。`ToolSearchProperties:245` 早就记过同一个坑，这次是没照着它写。
