# 踩过的坑

> 这一份是给后面接手的人（人和 AI 都算）看的：**这些坑在代码里看不出来，只会再犯一次。**
> 每条都写成"现象 → 根因 → 现在的做法"三段，因为只写现象的话，下次还是会往同一个地方掉。

## 一、主备降级：换供应商时工具会丢

**现象**：主模型失败、备模型接住了，`querySales` 却不见了。真实链路上的回答变成
"我无法直接访问数据库，请确认口径"——没崩、没超时，只是再也查不到数。降级于是只剩
"还能说话"，不再是"还能干活"。

**根因**：各家 `ChatOptions` 互不兼容，降级时必须把参数翻译成备模型那一型（否则强转当场
`ClassCastException`）。而翻译时只搬温度、topP 这类**标量**是不够的——工具回调与工具上下文
不在标量里。

**现在**：主备切换时工具回调与工具上下文跟着一起搬，由模型路由那份测试钉住。
**判据是"备模型看得到工具"，不是"降级没抛异常"**——后者假模型也能给你绿。

## 二、主备降级：模型内部的重试会把降级拖成分钟级

**现象**：真实联调时等了 **4 分 40 秒**还没轮到备模型，用户看到的是一直转圈。

**根因**：两层重试相乘。Spring AI 默认给 `DeepSeekChatModel` 套的重试模板是 10 次、2 秒起、
×5 递增、上限 180 秒；上层还有路由在"换一家"。

**现在**：模型内部只留短重试（`RetryUtils.SHORT_RETRY_TEMPLATE`：10 次 × 100ms，合计约 1 秒），
超时预算花在**换供应商**上，而不是在同一家身上等。通义那侧的 SDK 重试同样关掉（`maxRetries(0)`）。

这两个坑的共同点：**在任何一张假模型测试里都不会红**——假模型既不会真的失败，也不需要真的工具。

## 三、Boot 4 的 Flyway 自动配置搬了家

**现象**：应用起来了、日志干净，但表一直不建。业务侧报"连不上库"，看的人去查网络。

**根因**：Boot 4 把 Flyway 的自动配置拆成了独立 artifact。只有 `flyway-core` 在 classpath 上时，
`spring.flyway.enabled=true` 是一句**没有任何东西在执行**的配置——不报错、不警告，
日志里不出现 Flyway 三个字。

**现在**：显式引 `spring-boot-flyway`，它跟着迁移脚本一起放在 `claw4j-agent`（`V3`~`V5` 的住处）；
"应用起来就迁到最新版"这件事由 `MigrationCompositionTest` 盯着。
**教训**：配置了但没生效，比不配置更难查。

## 四、SQL 守卫：两种写法的取舍

**现象**：守卫不是"正则能不能匹配"的问题，是两个具体的坑。

- **注释里夹分号**（`select 1 -- ; drop table t`）：字符串层面看是多语句，数据库层面是一条。
  所以校验前必须先去掉注释与字符串字面量。
- **行上限不能用 `limit` 拼**：模型自带的 `order by ... limit 10` 后面再拼一个 limit 就是语法错误。
- **包装之前要补一个换行**：模型很常写以行注释结尾的语句（`-- 只看华东`），
  紧跟着拼 `)` 会把 `) as claw4j_limited limit N` 整段吞进注释里——合法查询变成语法错误，
  而模型拿到的是一条**与被问的问题无关**的报错，自纠错于是朝错误方向猜。
  补换行不改语义、不需要认识方言；剥注释会改掉模型写的文本条件，所以不剥。

**现在**：行上限**包一层子查询**，包之前保证原句末尾有换行。顺手的好处是把 DML 挡在解析阶段——
PG 的子查询里不能是 `insert` / `update` / `delete`。

## 五、`spring.ai.tools.limits.*` 到不了我们这条链

**现象**：配了预算上限，却回到了默认的 40 / 150（那是给分页取数设计的值），一次提问烧几百次往返。

**根因**：`ChatClient` 是我们自己 `new` 的，五参重载里传进去的 `ToolCallingManager` 才是生效的那个；
自动配置那个只有在使用 Boot 注入的 `ChatClient.Builder` bean 时才用得上。

**现在**：预算由 `ToolCallBudget` 显式收紧，两个数字**各有独立的一条测试钉着**。
哪天改成注入 bean，这两个数字会静默退回默认值——**这条修改本身没有失败信号，只能靠测试。**

## 六、造不出来的场景要用假工具逼出来

上面那条的总数上限（6）比单工具上限（3）大，而当时只注册了一个工具——
"整轮 6 次"在单工具场景下**永远撞不到**。与其留一个没人能证明它在生效的数字，
测试里干脆造了三个假工具把它逼出来（三个各调 2 次，第 7 次落在还没调满的那个上）。

**一条通用做法：红线守的是"还没发生的风险"，就不是靠"跑一遍没红"证明它在生效的，
必须造出它会红的那一刻。**

## 七、Subagent 白名单：一个空名单被当成了"全部权限"

**现象**：示例里那个只该看一条 SQL 的复核员，实际拿到了 `mail_send` 与 `run_script`。
不报错、不告警，没有任何日志比平时多一行。

**根因**：解析借用了社区包的 `MarkdownParser`，它是逐行找 `key: value`，
`- querySales` 这种没有冒号的行**整行丢掉**。于是 `tools:` 解析成空串、`names()` 返回空名单，
而 `selectTools()` 第一行就是"空名单 = 继承全部可用工具"。
两处各自都"合理"，合起来就把一个写坏的配置变成了权限放大。

**现在**：front matter 由本项目自己解析（`FrontMatter`），`- a` 与 `a, b` 都收；
**"没写这一节"与"写了但解析不出名字"严格分开**——前者才是继承全部，后者按定义错误失败。
**教训：任何"空 => 全部"的默认值，都要配一条"空从哪来"的检查**。
默认值本身没错，错在没区分"没写"与"写了但没读懂"。

## 八、主备降级："任何异常都换一家"会把确定的错误拖成两次往返

**现象**：key 失效（401）时，用户等了两轮网络往返，最后拿到几条异常捆在一起的消息，
认不出是哪一家、什么错。

**根因**：`RoutingChatModel` 用 `catch (RuntimeException)` 一刀切，一条确定的错误
被当成"也许下一家行"。省下的解析工作，换成了排查时的一段空白。

**现在**：`ModelFailures` 一处判断（沿 `getCause()` 走完整条链）：429 / 5xx / 连接失败 / 超时降级；
401 / 403 / 400 / 422 / 响应解析不了 / 本地构造错误直接抛并点名哪一家。
**认不出的失败按不降级处理**——降级要保住"只有明确知道换一家可能好时才换"这个能被讲清的含义。

## 九、"通道连上了"不等于"配置读全了"

**现象**：日志一切正常（`飞书通道就绪：长连接已建立`、`Started Claw4jApplication`），
群里 @ 机器人却永远回"没有权限：你的飞书账号还没有在 Claw4J 里登记"——
而那个 `ou_...` 明明已经写进 `application-local.yml` 的 `roles.read-only.users`。

**根因**：启动命令漏了 `-Dspring-boot.run.profiles=local`，`application-local.yml` **整份没被加载**，
`claw4j.channel.feishu.roles.*.users` 于是根本不存在。它照样能连，是因为凭据来自
`set -a && . ./.env` 导出的环境变量，`application.yml` 里 `${FEISHU_APP_ID:}` 直接取到了。
**两条配置来源，一条在、一条不在，而"通道就绪"这个信号对两处都成立**——
凭据对不代表角色表读到了。

**现在**：
- 启动必须带 `-Dspring-boot.run.profiles=local`（否则 local 那份整份不加载）；
  凭据则随模块传递，构建不需要任何额外开关。**"必须记得带个参数才能读到自己写的配置"
  这种前提越少越好**——它只在 `mvn` 那一层存在，换个入口（`java -jar`、IDEA）就没了。
- `spring-boot:run` 的工作目录是**模块目录** `claw4j-app`，而 `compose.yaml` 在仓库根；
  local 又会打开 `spring.docker.compose`，于是启动直接失败
  `IllegalArgumentException: 'files' content [compose.yaml] must exist`。
  库已经在跑时加 `SPRING_DOCKER_COMPOSE_ENABLED=false`——compose 的职责是"帮忙拉起"，
  不是"没有它就不能跑"。同一个工作目录差异也解释了 `.env` 为什么必须有 `./` 与 `../` 两条 import 路径。
- **判据是日志里那行 `The following 1 profile is active: "local"`**。没有它，
  "通道就绪"只能证明凭据对，不能证明角色表读到了；而这两种情况在群里长得完全一样。

## 十、"参数配上了"不等于"有人会调它"

**现象**：`SessionMemoryAdvisor.Builder` 上明明有 `compactionTrigger` 与 `compactionStrategy`
两个参数，配上去、启动不报错、日志也没有异常——长对话却照样把整段历史拼进提示词，
提示词一路涨到上下文上限。

**根因**：`spring-ai-session` 0.10.0 的 `SessionMemoryAdvisor` **从不调用
`SessionService.compact`**（`javap -c` 里一次都没有）。那两个字段只是被存进对象，
没有任何一段代码读它们。`FaultTolerantSessionService.compact` 那条"压缩失败返回 null"
的分支注释里其实已经写了"这条路径不会被走到"——当时把原因归给了 M1 没配 Trigger，
真正的原因是这个 Advisor 根本不压。

**判据**：判断一个框架参数有没有用，不能看 Builder 上有没有那个方法，
要看**谁读它**。`javap -c` 搜一遍方法调用是最快的办法；其次看它文档写的触发时机
与现有代码里有没有对应的调用点。这个仓库已经因为"看着像"踩过一次
（`com.larksuite` 那条永不命中的 ArchUnit 规则）。

**现在**：压缩走自己的 `SessionCompactor`，在 `PromptComposer` 拼这一轮请求时、进模型之前调一次。
`SessionMemoryAdvisor` 上刻意**不配**那两个参数——配了只会让读代码的人以为压缩已经生效。
顺手把 `RecursiveSummarizationCompactionStrategy` 的一个约束记下来：
`overlapSize`（默认 2）必须小于 `maxEventsToKeep`，配成 1 或 2 会在 `build()` 抛异常，
所以 `events-to-keep` 的下限是 3。

## 十一、"按关键词检索"不等于"中文也按关键词"

**现象**：工具检索开着（工具数超过 20），中文提问时模型调 `toolSearchTool`，返回候选为空，
接着回答"我没有这个能力"——而那个工具确实注册了，描述也写了。

**根因**：`RegexToolIndex` 把查询按**空白与标点**切词
（`split("[\\s,;:.!?()\\[\\]{}\"']+")`），**不做中文分词**。一整句中文因此是**一个** token，
转成 `(?i)(上次华东区的口径怎么定的)`，要求工具名或描述里包含这整串——不可能命中。
实测同一份索引：

```
"回忆 历史 会话"      → recall_session
"查询历史对话 关键词"  → recall_session
"回忆以前说过的话"     → （空）
"上次华东区的口径怎么定的" → （空）
```

**现在**：系统提示词里明写"用 2~4 个空格分隔的关键词，不要写成完整的一句话"，
并解释"整句会被当成一个词"。这不是措辞偏好——改回"用一句话描述你需要的能力"，
中文场景下就等于检索永远不命中，而且日志上看不出哪里错了。
`ToolSearch` 里那段文案要有用例守着：用真的 `RegexToolIndex` 分别验"空格分词命中"
与"整句落空"，两条都在，文案才改得动。

**遗留**：这类问题要换 `VectorToolIndex`（票 05 的 pgvector）才根治。在那之前，
中文工具检索的召回质量取决于模型肯不肯按空格写词——它在提示词里被告知了，但没人能保证。

## 十二、"回答的第一行"不等于"回答"

**现象**：真链路验收时日志里是 `出站回答 chatId=... text=上周华东区成交额：**99,999.00**`，
据此判定"只给了数字、没给口径"，于是去改系统提示词补要求。而回答其实是多行的，
后半截正好是那三条口径。

**根因不在代码，在读日志的方式**：按关键字过滤读取日志时，**游标会往前走**，
不匹配的行不会在后续读取里再出现一次。于是"过滤结果里只有第一行"被当成了"全文只有第一行"。
多行文本在日志里就是多行——首行带 logger 前缀，续行不带，一眼看过去很像一条独立日志。

**现在**：判断"回答内容"只看两处之一——**不过滤**的完整日志，或者通道真正发出去的东西
（那次是语义缓存里落库的答案）。一行日志能证明"发了"，证明不了"发了什么"。

代价说明：这个误判导致一次多余的改动（给系统提示词加"必须把口径写进回答"），
改动本身语法正确、用例也写了，只是**前提是错的**——模型本来就会写口径。
如果没去查落库的全文，这条要求会一直留在提示词里，白占 token 还让下一个人以为
"不写这句模型就不给口径"。

## 十三、"接口声明了这个参数"不等于"这个参数被用上了"

**现象**：Spring AI 的 `SemanticCache` 接口有这两组方法，看起来天然支持上下文隔离：

```java
void set(String query, ChatResponse response);
default void set(String query, ChatResponse response, String contextHash);
Optional<ChatResponse> get(String query);
default Optional<ChatResponse> get(String query, String contextHash);
```

反编译 default 实现：**它直接调两参版本，把 `contextHash` 丢掉了。**

```java
default void set(String query, ChatResponse response, String contextHash) {
    this.set(query, response);       // contextHash 没用上
}
default Optional<ChatResponse> get(String query, String contextHash) {
    return this.get(query);          // 同上
}
```

**后果**：实现类如果只实现 `abstract` 方法就收工，上下文隔离**静默失效**——
任何权限、任何时间窗的缓存互相命中，不报错、不缺功能，只是偶尔给出别人的答案。
这个问题在 code review 里也看不出来：接口签名上那个参数明明白白写着。

**现在**：我们**不实现这个接口**，整套用官方的 `DefaultSemanticCache`（2026-11-09 第二次方案变更）。
这条坑的价值变成"读官方代码时的第一刀"：`SemanticCacheAdvisor` 传下去的 `contextHash`
是 `SHA-256(系统提示词)` 这个字符串，不是"上下文对象"。看到 `ctx` 就以为能拿到会话与权限，
是那次走错路的起点——advisor 手里确实有 `ChatClientRequest`（我们的 `Principal` 就在
`context()` 里），但它在调缓存时只传两个字符串，而算这个字符串的方法是 private 的。

**更普遍的一条**：`default` 方法常被用来"不给旧实现添负担"，代价就是新参数被静默忽略。
读框架接口时看到 `default`，要去反编译它默认干了什么——
尤其是那些"多了一个参数、多了一层安全语义"的方法。javadoc 通常不会写这个。

## 十四、"整类一起红"不等于代码坏了

**现象**：跑测试时，第二个自己要起容器的测试类整类五条一起 ERROR，
`Caused by` 停在 `Unable to obtain connection from database: An error occurred while
setting up the SSL connection`（`SQL State 08P01`）。**单独跑这个类，五条全绿。**

**根因**：不是代码。两个测试类各自 `POSTGRES.start()`，谁先跑由类顺序决定；
Docker Desktop 内存紧的时候，后起的那个容器连接会在 SSL 握手阶段断掉，
Spring 把它包成"数据库连不上"——看起来像迁移、配置或 JDBC URL 坏了。

**判据**：失败发生在**启动那一关**（`Failed to load ApplicationContext`），且 `Caused by`
落在连接 / SSL / 端口上时，先**单跑这一个类**。单跑绿就是环境争抢，别顺着报错改代码；
单跑也红才是真问题，那时候才轮到看 DDL 与 migration。

**现在**：全量 `./scripts/verify.sh` 多次跑没有复现（串行、容器及时回收）。
遇到时先单跑一次；连续两次单跑都红，再当缺陷查。

**要分清两类"红"**：可以放过的是"环境抢内存"，判据是单跑即绿；
同一类单独跑也时红时绿属于另一回事——那说明测试自己依赖了顺序或共享状态，必须查到底。


## 十五、"文件删了"不等于"它不在了"：`target/` 里还有一份

做"删掉某个文件，对应的用例必须红"这类变异时，只删 `src/` 下的源文件是**不够**的：
`process-resources` 早先把上一份复制到了 `target/classes/`，而 Maven 不会删除陈旧产物。
于是用例读到的还是那份副本，**变异不红**——你会以为"这条用例没守住"，或者更糟，
以为"这个文件本来就没人用"。

本仓库踩过一次：删掉 `claw4j-example-sales` 的 `V1__business_schema.sql`，
`SalesQueryTest` 13 条照样全绿；把 `target/classes/db/migration/V1__business_schema.sql` 一起删掉之后，
13 条全部 ERROR `relation "business.region" does not exist`。

**判据**：凡是"删文件 / 改文件名 / 搬目录"的变异，先确认产物里也变了。
最省事的做法是变异前跑一次 `clean`，或者直接删 `target/` 下对应的那一份；
不要用"用例绿了"来反推"这个文件没用"。

**搬移同样会留副本，而且更阴**：M6-04 把 `V3`~`V5` 从 `claw4j-capability` 搬到 `claw4j-agent` 之后，
`claw4j-capability/target/classes/db/migration/` 里那三份旧拷贝还在，于是**两个 jar 里各有一份同号迁移**。
Flyway 遇到同版本、同校验和的两份不会报错，它去重——也就是说"搬完了"的假象能一直活到某天
两份的内容不再一样，那时才会以一句与"谁和谁撞了"无关的话报出来。
`unzip -l <jar> | grep '\.sql'` 看一眼归属，比读依赖树更有用。

## 十六、dependencyManagement 里"后声明的 BOM 赢"是错的，先声明的才算

加 OpenTelemetry 依赖（P14）时踩的。当时按"后 import 的 BOM 盖掉前面的"把
`opentelemetry-bom` 放在 Boot BOM **之后**，结果 `opentelemetry-exporter-otlp` 仍解析成
Boot BOM 的 `1.62.0`——而本地仓库一个 1.62.0 的 jar 都没有，离线构建直接红：

```
Cannot access central ... in offline mode and the artifact
io.opentelemetry:opentelemetry-exporter-otlp:jar:1.62.0 has not been downloaded from it before
```

移到 Boot BOM **之前**，整条链立刻变成 1.35.0（`dependency:tree` 逐个确认过）。
结论：**同一份 dependencyManagement 里，先声明的那份说了算**，后 import 的 BOM
不会覆盖已经定下的版本。

两条要一起记住：

- **只给直接依赖写 `<version>` 不够**。传递依赖（sdk-logs、exporter-otlp-common、
  exporter-sender-okhttp、sdk-extension-autoconfigure-spi）仍然按 BOM 解析，
  于是会出现"我明明写了 1.35.0，报错却是 1.62.0"。
- **显式条目压过任何 import**。仓库里 testcontainers 那段注释写"后声明的赢"，
  它之所以看起来成立，是因为那里还额外写了 `testcontainers` / `junit-jupiter` 的显式条目。
  没有显式条目时只能靠顺序。

判据：改完 BOM 顺序**必须跑一次 `dependency:tree` 看版本**，不要凭"应该盖掉了"下结论。

## 十七、`<resources>` 一写下去，整个 `src/main/resources` 就换了处理方式

P16 要让核心报出自己的版本号，而两条"免费"的路都不通：jar 清单里没有 `Implementation-Version`，
`META-INF/maven/.../pom.properties` 又有、却只存在于 jar 里（`target/classes` 下没有，开发态读不到）。
于是自己生成一份被 Maven 过滤的 `META-INF/claw4j-core.properties`。

两条都是加完才发现的：

- **只写一条 `filtering=true` 的 `<resource>`，等于把整个目录都过滤了**。这个仓库的
  `src/main/resources` 里躺着 Flyway 的 `db/migration/V*.sql`，SQL 里一旦出现 `${`，
  过滤会把它替换成空串——迁移照样"成功"，内容缺了一块。所以必须两条：一条 `filtering=true`
  + `includes` 点名那个文件，一条 `filtering=false` + 同一个 `excludes`。
- **被过滤的 `.properties` 有独立编码，与普通资源不是一回事**。不配 `propertiesEncoding` 时
  它走 ISO-8859-1，文件里的中文注释进产物就是乱码。而它**不报错**——值本身常常是 ASCII，
  构建只打一行 `The encoding used to copy filtered properties files has not been set`。
  这一项只能配在 **`maven-resources-plugin` 的 `<configuration>`** 里：POM 的 `<resource>` 元素
  没有这个字段，写进去 POM 直接解析失败（`Unrecognised tag: 'propertiesEncoding'`）。

判据：加完 `<resources>` 之后别看构建绿不绿，去看产物——
`unzip -l <jar> | grep '\.sql'`（迁移还在不在）与 `cat target/classes/META-INF/x.properties`
（中文还在不在）。

## 十八、"jar 里查不到"不等于"没有"：`strings` 报 fat file，toybox `grep` 恒空

票 05 要确认三件事：`EventFilter#applyWindow` 是前向切片还是倒序窗口、
`containsPattern` 的转义顺序、`fromUtc` 按哪个时区解释。三次"查不到"里有两次是工具在骗人：

- `strings spring-ai-session-jdbc-0.10.0.jar` → `file format not recognized`。它是 zip，
  不是纯文本，`strings` 对这种输入只能报错。
- `javap -p -c Xxx | grep 'select\|where'` → 空，而常量池里明明有 `SELECT`。
  本机 bash 的 `grep` 是 toybox 0.8.13，**不认 BRE 的 `\|`，且不报错、恒返回 0 行**。
  据此得出的"这个方法里没有 SQL"就是错的。

有效的姿势只有一条链：**解包 → `javap -p -c` 重定向到文件 → 用 Grep 工具查那个文件**。

```bash
cd /tmp && unzip -o -q ~/.m2/repository/org/springaicommunity/spring-ai-session-jdbc/0.10.0/*.jar -d saj
JAVA_HOME=.../jdk-21.jdk/Contents/Home $JAVA_HOME/bin/javap -p -c org.springframework.ai.session.jdbc.JdbcSessionRepository > /tmp/jsr.txt
# 然后用 Grep 工具查 /tmp/jsr.txt
```

判据：一次"没找到"不能当结论。要么你能说出"用哪个工具、在什么形态的输入上"找到它长什么样，
要么就换一种工具再查一遍——**工具报错与工具没找到是两件事，而后者不会吭声**。

## 十九、"框架组件建出来了"不等于"它接了观测"：不传 `ObservationRegistry` 就是 NOOP

同一个错犯过两次。第一次在 embedding：`OpenAiEmbeddingModel` 建的时候没传
`observationRegistry`，Jaeger 里一条 embedding span 都没有，`EmbeddingObservationTest` 的注释
留着那次现场。第二次在向量库：`PgVectorStore.builder(jdbc, embeddings)` 后面少了
`.observationRegistry(...)`，`claw4j.rag.retrieve` 下面本该有一条向量检索的 span 与指标，
实际一条没有。

两次的共同点不是手滑，而是**默认值恰好是"安静地什么都不做"**：`AbstractVectorStoreBuilder`
的构造器把字段初始化成 `ObservationRegistry.NOOP`（1.1.5 字节码可验），模型那边是 builder
不传就不装 handler。它们都能启动、都能检索、都能回答，只是 trace 上缺一段。

判据：**凡是 Spring AI 的组件（ChatModel / EmbeddingModel / VectorStore / Tool），建的时候
必须显式决定"接哪个 `ObservationRegistry`"**——传容器里那个，或者写一句注释说明为什么不要。
"没写"不是第三种选择，它等于 `NOOP`。

验的办法不看代码看实例：`ObservationRegistry` 用容器里那个，然后确认对应的 span 名在
`/actuator/metrics`（每个 Observation 都会注册一个 timer）或控制台 span 里出现过一次。
组件不暴露 getter 时，用例照字段名反射读，字段改名那天它会红——那正是它该红的时候。
