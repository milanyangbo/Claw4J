# 01: `/api/**` 上 HMAC 签名，缺密钥就起不来

**What to build:** 业务口的请求必须带 `(timestamp, signature)`，签名覆盖方法、路径、时间戳、用户与报文摘要；
时间窗 5 分钟。开关默认关；打开而没给密钥 → 启动失败。

**裁决：** [ADR-0068](../../../docs/adr/0068-http-entry-signature-and-elevated-audit.md)

**Blocked by:** —

**Status:** open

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
| 正确签名放行 | `HttpSignatureFilterTest#acceptsCorrectlySignedRequest` | 类不存在 | ❌ |
| 报文被改一个字符 → 401 | `HttpSignatureFilterTest#rejectsTamperedBody` | 类不存在 | ❌ |
| 时间戳超出 5 分钟 → 401 | `HttpSignatureFilterTest#rejectsStaleTimestamp` | 类不存在 | ❌ |
| 用 u1 签的串发给 u2 → 401 | `HttpSignatureFilterTest#rejectsSignatureMadeForAnotherUser` | 类不存在（这一条守的是"USER 必须在串里"） | ❌ |
| 缺头 → 401 | `HttpSignatureFilterTest#rejectsMissingHeaders` | 类不存在 | ❌ |
| 开开关但密钥空 → 构造即失败 | `HttpSignaturePropertiesTest#refusesToStartWhenEnabledWithoutSecret` | 类不存在 | ❌ |

复核：待跑

## 缺口

- **重放窗口没堵**：5 分钟内截获的 `(timestamp, signature)` 可配同路径任意报文重放。补 nonce 要共享存储，
  本票不做，写在 ADR-0068 的代价里。
- **密钥轮换**：单密钥，换的时候窗口内的请求全失败。双密钥并存留到下一版。
- **示例不给 curl 签名脚本**：验收时要么用网关，要么现写一段 `openssl dgst -sha256 -hmac`。本票在
  README 只加一句指针，不贴脚本（贴了就会漂）。
