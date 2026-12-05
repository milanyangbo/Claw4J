package io.github.claw4j.agent;

import io.github.claw4j.agent.advisor.AdvisorOrder;
import io.github.claw4j.agent.advisor.AgentContextAdvisor;
import io.github.claw4j.agent.advisor.PiiRedactionAdvisor;
import io.github.claw4j.agent.advisor.SandboxPromptSection;
import io.github.claw4j.governance.approval.ApprovalProperties;
import io.github.claw4j.governance.approval.ApprovalRequiredToolCallback;
import io.github.claw4j.governance.approval.ApprovalRequiredTools;
import io.github.claw4j.governance.approval.ElevatedProperties;
import io.github.claw4j.governance.approval.Elevations;
import io.github.claw4j.governance.audit.ToolCallAudit;
import io.github.claw4j.agent.channel.ConversationDelivery;
import io.github.claw4j.model.config.ModelConfiguration;
import io.github.claw4j.model.config.ModelProperties;
import io.github.claw4j.agent.observability.MeteredToolCallback;
import io.github.claw4j.agent.observability.ToolEventObservationHandler;
import io.github.claw4j.observability.MeteredToolIndex;
import io.github.claw4j.tool.untrusted.UntrustedToolCallback;
import io.github.claw4j.agent.persona.AgentProperties;
import io.github.claw4j.agent.persona.BuiltinPersona;
import io.github.claw4j.agent.session.SessionScopeProperties;
import io.github.claw4j.toolaccess.ToolPolicyAssembler;
import io.github.claw4j.toolaccess.ToolCategories;
import io.github.claw4j.toolaccess.ToolSearch;
import io.github.claw4j.toolaccess.ToolSearchProperties;
import io.github.claw4j.toolaccess.ToolDescriptionTranslator;
import io.github.claw4j.toolaccess.ToolVectorStore;
import io.github.claw4j.model.catalog.ModelRole;
import io.github.claw4j.model.routing.ModelRoles;
import io.github.claw4j.toolaccess.ToolsProperties;
import io.github.claw4j.agent.turn.ChatClientAgentPort;
import io.github.claw4j.agent.turn.ConversationLane;
import io.github.claw4j.exec.ExecProperties;
import io.github.claw4j.exec.sandbox.SandboxProperties;
import io.github.claw4j.tool.ToolCatalog;
import io.github.claw4j.domain.port.AgentPort;
import io.github.claw4j.domain.port.Approvals;
import io.github.claw4j.domain.principal.ToolPolicyContext;
import io.github.claw4j.domain.principal.ToolPolicyPipeline;
import io.github.claw4j.domain.principal.ToolProfile;
import io.github.claw4j.domain.principal.ToolTier;
import io.github.claw4j.domain.turn.TurnEventSink;
import io.github.claw4j.domain.principal.ToolTierRegistry;
import io.github.claw4j.persona.Persona;
import io.github.claw4j.persona.PersonaCatalog;
import io.github.claw4j.persona.PromptComposition;
import io.github.claw4j.persona.PromptSection;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.SimpleLoggerAdvisor;
import org.springframework.ai.chat.client.advisor.api.Advisor;
import org.springframework.ai.chat.model.ChatModel;
import org.springaicommunity.agent.tools.ToolCallListener;
import org.springaicommunity.agent.tools.ToolCallListeners;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.toolsearch.ToolIndex;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Agent 的最小装配：一个系统提示词加一条 Advisor 链。
 *
 * <p>Advisor 链是 2.x 的统一抽象，鉴权已在其上（M1-03），脱敏与记忆后续也挂在这里（ADR-0007）。
 * 装配点固定之后，加一条能力只是加一个 bean，不需要改调用方。
 *
 * <p>注册为自动配置而不是显式 {@code @Configuration}，是为了让其它模块引入依赖即可生效，
 * 不必要求调用方把 {@code io.github.claw4j.agent} 加进组件扫描路径。
 */
@AutoConfiguration
@EnableConfigurationProperties({ToolSearchProperties.class, ToolsProperties.class, AgentProperties.class,
        io.github.claw4j.agent.turn.TurnVisibilityProperties.class,
        ElevatedProperties.class, io.github.claw4j.governance.quota.QuotaProperties.class,
        io.github.claw4j.governance.prompt.PromptArchiveProperties.class})
public class AgentAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(AgentAutoConfiguration.class);

    /**
     * 这次生效的人设：配了目录就从目录里选，没配就用内置的那份最小人设。
     *
     * <p>它在装配期定一次，这是有意的：换一个人设要重启，与 P09 换档位同一条理由——热切换会让
     * 已经在跑的 run 与新配置出现两种真相，恢复时读哪一份说不清。
     *
     * <p>但内容（时间那一行）不在这里定死，那是 {@link AgentContextAdvisor} 每轮算的。两件事
     * 分开之后，「人设是配置」与「时间是活的」各自成立。
     *
     * @param agent agent 配置，取人设目录与默认名
     * @return 人设目录，选中项已定
     */
    @Bean
    public PersonaCatalog.Catalog personaCatalog(AgentProperties agent) {
        if (!agent.hasDirectory()) {
            return PersonaCatalog.single(BuiltinPersona.get(), List.of(), List.of());
        }
        return PersonaCatalog.load(Path.of(agent.directory()), agent.defaultName());
    }

    /**
     * 每轮拼系统提示词的 Advisor。
     *
     * <p>它是普通 Advisor bean，{@link #chatClient} 里那条 {@code ObjectProvider<Advisor>}
     * 会自动收进去，不需要在装配方法里点名。这正是 ADR-0007 说的「加一条能力只是加一个 bean」。
     *
     * @param personas 人设目录
     * @param agent agent 配置，取时区
     * @return 人设与口径的拼装 Advisor
     */
    @Bean
    public AgentContextAdvisor agentContextAdvisor(PersonaCatalog.Catalog personas, AgentProperties agent,
                                                   ObjectProvider<SandboxProperties> sandbox,
                                                   ObjectProvider<ExecProperties> exec) {
        // 沙箱开着时多一段"你在容器里、工作区是容器的工作目录"。要不要附带白名单的形状，看执行配置。
        // 加在这里而不是写进 house-rules.md：那句话只在沙箱开着时成立，写死之后关掉沙箱的部署
        // 也会被告知"你在容器里"，模型就会去容器路径找本该在宿主上的文件。
        List<PromptSection> sections = new ArrayList<>(personas.sections());
        SandboxPromptSection.of(sandbox.getIfAvailable(), exec.getIfAvailable()).ifPresent(sections::add);
        // Clock 必须带时区：容器里默认通常是 UTC，晚上八点之后"今天"在模型那里是明天。
        return new AgentContextAdvisor(personas.selected(), sections, personas.glossary(),
                Clock.system(agent.zone()));
    }

    /**
     * 工具执行变成会话事件（{@code tool.started} / {@code tool.finished}）。
     *
     * <p>消费的是 Spring AI 在 {@code DefaultToolCallingManager} 里自己开的那条 {@code spring.ai.tool}
     * 观测，所以不包 {@code ToolCallback}、不碰工具执行；页面上那些"它在用什么"的卡片全靠它。
     *
     * <p>总线的实现（{@code ChatEventBus}）在通道模块、比这一层后装配，所以这里收的是
     * {@link ObjectProvider}，发的时候才取——取不到就当没人看，什么都不发生。
     *
     * @param sinks 会话事件沉口，可能不存在（只起了 Agent 没起通道的部署）
     * @return 这个 handler
     */
    @Bean
    @ConditionalOnMissingBean
    public ToolEventObservationHandler toolEventObservationHandler(ObjectProvider<TurnEventSink> sinks,
                                                                  io.github.claw4j.agent.turn.TurnVisibilityProperties visibility) {
        return new ToolEventObservationHandler((chatId, type, text, executionId) -> {
            TurnEventSink sink = sinks.getIfAvailable();
            if (sink != null) {
                sink.emit(chatId, type, text, executionId);
            }
        }, visibility.toolProgressDetailed());
    }

    /**
     * 等单例全部就绪再把 handler 挂到观测注册表上。
     *
     * <p><b>不能</b>在 {@link #toolEventObservationHandler} 里直接挂：那样这个 bean 构造期就要
     * {@code ObservationRegistry}，而注册表自己也在建，Spring 会判成循环依赖（app 模块 26 条上下文
     * 用例一起红过）。{@link SmartInitializingSingleton} 跑在单例都就绪之后，那时取是安全的。
     *
     * <p>没有注册表时留一句 WARN：没有它，页面上"永远没有工具卡片"与"这一轮本来就没调工具"
     * 长得一模一样。
     *
     * @param handler 要挂的 handler
     * @param observations 观测注册表，可能不存在
     * @param sinks 只用来判断"有没有人在收"，好决定 WARN 要不要打
     * @return 挂钩动作
     */
    @Bean
    public SmartInitializingSingleton toolEventsOnObservationRegistry(ToolEventObservationHandler handler,
                                                                    ObjectProvider<ObservationRegistry> observations,
                                                                    ObjectProvider<TurnEventSink> sinks) {
        return () -> {
            if (sinks.getIfAvailable() == null) {
                log.debug("没有会话事件沉口，工具事件不会发");
                return;
            }
            ObservationRegistry registry = observations.getIfAvailable();
            if (registry == null || registry.isNoop()) {
                log.warn("没有观测注册表，工具事件发不出来：页面上会只有正文、没有工具卡片");
                return;
            }
            handler.attachTo(registry);
            registry.observationConfig().observationHandler(handler);
            log.debug("工具事件已挂到观测注册表：{}", registry.getClass().getSimpleName());
        };
    }

    /**
     * 这个部署的工具清单，以及它是按哪一档筛出来的（P11 起有两个消费者）。
     *
     * <p>清单提成 bean，而不是留在 {@link #chatClient} 里的局部变量：第二个出口（暴露成 MCP
     * server）出现之后，两条路各收一遍工具，等于把 P09 的档位、计量包装、权限登记各自再实现一遍，
     * 漂了也不会报错——外部客户端会看到一个看起来正常、其实绕过了三道门的清单。两个出口吃同一份，
     * 才能把「外部看到的」写成「模型能用的」子集，一份可以断言，两份各自算就不行。
     *
     * <p>给出去的是活视图（票 03）：每次 {@code tools()} 都重新收一遍来源。MCP 那一层按 server
     * 记状态、连不上就后台退避重试，这一轮看得见哪些只能到那时才知道；装配期拍下的快照会让恢复之后
     * 的能力永远回不来。两处日志（档位落点、MCP 恢复）因此按「结论变了没有」去重，见
     * {@code signatureOf}。
     *
     * @param toolCallbacks 单个工具形态的来源
     * @param toolCallbackProviders 成组工具形态的来源
     * @param meterRegistry 指标注册表，可能不存在
     * @param audit 审计接缝，可能不存在
     * @param observations 观测注册表，可能不存在；给它是因为工具回调要从当前观测里读这一次的
     *     调用编号（票 06）。取不到就是没有这个能力，不影响调用
     * @param tierRegistries 各模块声明的档位登记表
     * @param toolPolicy 全局档位策略；人设文件里的 {@code tier} 覆盖它（只覆盖档位，不覆盖
     *     allow / deny）
     * @param personas 人设目录，取选中人设的名字与档位
     * @param agentProperties 时区与目录，只用于启动日志
     * @param gates 审批门，可能不存在（没装配持久化那一层时）
     * @param approvals 要人批的工具名单，可能不存在
     * @return 工具清单
     */
    @Bean
    public ToolCatalog toolCatalog(ObjectProvider<ToolCallback> toolCallbacks,
                                   ObjectProvider<ToolCallbackProvider> toolCallbackProviders,
                                   ObjectProvider<MeterRegistry> meterRegistry,
                                   ObjectProvider<ToolCallAudit> audit,
                                   ObjectProvider<ObservationRegistry> observations,
                                   ObjectProvider<ToolTierRegistry> tierRegistries,
                                   ToolsProperties toolPolicy,
                                   PersonaCatalog.Catalog personas,
                                   AgentProperties agentProperties,
                                   ObjectProvider<Approvals> approvals,
                                   ObjectProvider<ApprovalRequiredTools> required,
                                   ObjectProvider<SandboxProperties> sandboxProperties,
                                   ObjectProvider<ToolCallListener> listeners) {
        ToolProfile profile = profileOf(personas.selected(), toolPolicy);
        List<ToolTierRegistry> registries = tierRegistries.orderedStream().toList();
        // 沙箱是部署级的（mode=non-main 配了启动失败），所以这一轮的 sandboxed 就是它。
        SandboxProperties sandbox = sandboxProperties.getIfAvailable(SandboxProperties::defaults);
        boolean sandboxed = sandbox.containerized();
        // "这次用的是哪份人设、画像来自哪一层"必须能从日志里读出来。内置默认尤其要说：
        // 一份谁也没注意到的默认人设，比一份写错的配置更难查——前者没有任何报错，
        // 只是说话的方式不对。
        // 末尾那个指纹回答"是不是同一版"：光有人设名的话，改完正文重启，这一行逐字不变。
        log.info("这个部署的 agent 是 {}（{}），人设来自 {}；时区 {}；工具画像 {}（来自 {}）；人设指纹 {}",
                personas.selected().name(), personas.selected().description(),
                agentProperties.hasDirectory() ? agentProperties.directory()
                        : "内置默认（未配 claw4j.agent.directory）",
                agentProperties.zone(), profile.profile(),
                personas.selected().tier().isPresent() ? "人设文件的 tier" : "claw4j.tools.profile",
                PromptComposition.fingerprint(personas.selected(), personas.sections(), personas.glossary()));
        // 结论变了才打日志（见 signatureOf）：清单每轮解析，每轮都打一行"挡掉 0 个"会把真正的
        // 告警淹掉，而"清单变了"本身是值得留一行的事件。
        AtomicReference<String> reported = new AtomicReference<>();
        return new ToolCatalog(personas.selected().name(), profile, context -> {
            // 每轮现算：按模型那层可能换画像，按发送者 / 子 Agent 那几层再加几条收窄
            // （ADR-0030 裁决二）。全都在 select 之后，所以只能减不能加。
            ToolPolicyContext round = (context == null ? ToolPolicyContext.anonymous() : context)
                    .withSandboxed(sandboxed);
            ToolPolicyAssembler.Decision decision = ToolPolicyAssembler.decide(toolPolicy, round,
                    sandbox.tools(), mcpToolNames(registries));
            ToolProfile effective = decision.profile() == profile.profile()
                    ? profile
                    : new ToolProfile(decision.profile(), profile.allow(), profile.deny(),
                            profile.alsoAllow());
            List<ToolCallback> tools = collectToolCallbacks(toolCallbacks, toolCallbackProviders,
                    meterRegistry.getIfAvailable(), audit.getIfAvailable(),
                    observations.getIfAvailable(() -> ObservationRegistry.NOOP),
                    effective, registries,
                    new ToolPolicyPipeline(decision.layers()),
                    selection -> {
                        String signature = signatureOf(selection);
                        if (!signature.equals(reported.getAndSet(signature))) {
                            report(effective, selection);
                        }
                    });
            return withApprovalGate(withListener(tools, listeners.getIfAvailable()),
                    approvals.getIfAvailable(), required.getIfAvailable(ApprovalRequiredTools::none),
                    audit.getIfAvailable());
        });
    }

    /**
     * 提权状态：{@code /elevated} 改的那一份（票 06）。
     *
     * <p>内存里、按会话键存、带有效期。不放库，是因为它是一段对话的临时状态——
     * 重启之后重新决定才是对的（见 {@link Elevations} 的类注释）。
     *
     * @param properties 提权配置
     * @return 状态
     */
    @Bean
    @ConditionalOnMissingBean
    public Elevations elevations(ElevatedProperties properties) {
        return new Elevations(properties, java.time.Clock.systemUTC());
    }

    /**
     * 对话客户端，装配工具循环、Advisor 链与工具来源。
     *
     * <p>用哪个 ChatModel 由 {@code ModelConfiguration} 决定：有 key 装真实模型，一个都没有就启动
     * 失败（ADR-0011，没有 mock 兜底）。这里只管装配，不关心模型从哪来。
     *
     * <p>工具来自 {@link #toolCatalog}，不在这里再收一遍：那个 bean 同时也是 MCP server 的工具
     * 来源，两处各收一次就是两份清单，而两份一定会漂。
     *
     * @param chatModel 模型客户端
     * @param advisors 容器里所有 Advisor，按 order 挂上
     * @param observationRegistry 观测注册表，可能不存在
     * @param catalog 工具清单
     * @param toolIndex 检索索引
     * @param toolSearch 检索配置
     * @param agent agent 配置，取工具调用上限
     * @param personas 人设目录，只用于启动日志
     * @return 建好的 {@code ChatClient}
     */
    @Bean
    @ConditionalOnMissingBean(ChatClient.class)
    public ChatClient chatClient(ChatModel chatModel,
                                 ObjectProvider<Advisor> advisors,
                                 ObjectProvider<ObservationRegistry> observationRegistry,
                                 ToolIndex toolIndex,
                                 ToolSearchProperties toolSearch,
                                 AgentProperties agent) {
        ObservationRegistry observations = observationRegistry.getIfUnique(() -> ObservationRegistry.NOOP);

        // 工具循环的 manager 必须显式塞进来：走单参的 ChatClient.builder(chatModel)
        // 拿到的是框架内建的那个，用的是 40/150 的默认值，这里定的预算根本不生效
        // （细节见 ToolCallBudget 的类注释）。预算只有一个落点：ToolSearch.toolLoop。
        //
        // ToolIndex 是必填参数而不是 ObjectProvider：循环只有"检索"这一种，
        // 没有索引时唯一的出路是启动就失败，而不是悄悄退化成全塞。
        var toolCallingAdvisor = ToolSearch.toolLoop(toolSearch, toolIndex, observations,
                agent.toolCallLimit(), agent.toolCallLimitPerTool());

        return ChatClient.builder(chatModel, observations, null, null, toolCallingAdvisor)
                // 没有 defaultSystem：系统提示词由 AgentContextAdvisor 每轮拼（人设 + 口径 + 现在的时间）。
                // 放在这里的话，时间会在装配那一刻定死，进程跑一周还是启动那天。
                .defaultAdvisors(advisors.orderedStream().toList())
                // 工具**不在这里挂默认 provider**：默认 provider 展开时拿不到"这一轮谁在问、
                // 用的哪个模型"，而按发送者与按模型那几层正需要它（ADR-0030 裁决二）。
                // 每一轮由 {@code ChatClientAgentPort#promptOf} 显式传筛过的清单。
                // 漏传的失败姿势是"一个工具都没有"——比"全开"安全，且立刻能看出来。
                .build();
    }

    /**
     * 档位从哪来：人设写了就用它的，没写就用全局那份。
     *
     * <p>只覆盖档位、不覆盖 allow / deny：前者是「这个助手允许多宽」（销售助手永远不该跑脚本，
     * 哪怕部署的全局档位是 full），后者是「这套部署额外排除什么」，属于部署级的事实。让
     * allow / deny 跟着 agent 走的话，同一个助手换个部署就少了几个工具，而那正是 per-agent
     * 配置最容易变得说不清的地方。
     *
     * @param persona 选中的人设
     * @param tools 全局工具策略
     * @return 生效的档位与收窄规则
     */
    private static ToolProfile profileOf(Persona persona, ToolsProperties tools) {
        ToolProfile global = tools.toProfile();
        return persona.tier()
                .map(tier -> new ToolProfile(tier, global.allow(), global.deny(), global.alsoAllow()))
                .orElse(global);
    }

    /**
     * 工具检索用的索引：按 {@code claw4j.advisor.tool-search.index} 二选一。
     *
     * <p>两档都吃中文译文，所以"中文整句撞不上英文描述"这件事不再靠自研分词去补：
     * {@code lucene} 是纯本地的词频打分（库的默认），{@code hybrid} 再叠一路向量语义召回、
     * 按名次融合（应用的默认）。取舍写在 {@link ToolSearchProperties.Index} 上；
     * 这里只做选择，不替使用者猜。
     *
     * <p>分组与计量都在工厂里包好（{@link ToolSearch#index} 返回的已经是带分组的形状）：
     * 分组必须贴在每个检索实现上、在融合之前，包在外面会让某一组先被别组顶掉名额。
     *
     * <p><b>工具向量库不注册成 bean</b>：{@code RagAutoConfiguration} 的
     * {@code @ConditionalOnMissingBean(VectorStore.class)} 会因为多一个同类型 bean 静默退让，
     * 表现是知识库突然全空、日志里一句都没有。所以它在这里现场构造，只交给索引。
     *
     * <p>中文化（{@code zh-description}）只交给向量那一路：{@code regex} / {@code lucene} 读原文，
     * 因为实测描述变长会让中文二元组碰撞变多、纯关键字那一档反而下降（票 11 的对照表）。
     *
     * <p>容器里已有 {@code ToolIndex} 时整个让位：自定义实现比这四个开关更具体，
     * 硬塞一个只会让两边的清单各说各话。
     *
     * @param toolSearch   检索配置
     * @param jdbc         JDBC 句柄，只有 vector / hybrid 用得到
     * @param embeddings   向量模型，只有 vector / hybrid 用得到
     * @param dimensions   向量维度，必须与工具向量表一致
     * @param meterRegistry 指标注册表，可能不存在（没装 actuator）；那时照常检索、只是不记
     * @param translator    描述翻译器，只喂向量那一路；关着时是 {@code NONE}
     * @return 索引
     */
    @Bean
    @ConditionalOnMissingBean(ToolIndex.class)
    public ToolIndex toolIndex(ToolSearchProperties toolSearch, ObjectProvider<JdbcTemplate> jdbc,
                               ObjectProvider<EmbeddingModel> embeddings,
                               @Value("${claw4j.model.embedding.dimensions:1024}") int dimensions,
                               ObjectProvider<MeterRegistry> meterRegistry,
                               ObjectProvider<ToolDescriptionTranslator> translator) {
        VectorStore toolVectorStore = toolVectorStore(toolSearch, jdbc, embeddings, dimensions);
        // 计量包在**最外层**：包在里层记到的是收窄之前那一批（宽搜 15 条、过滤后 0 条，
        // 里层看到的是 15），那就答不了"模型到底看到几个"。
        return new MeteredToolIndex(
                ToolSearch.index(toolSearch, toolVectorStore, ToolCategories.of(toolSearch.categories()),
                        translator.getIfAvailable(() -> ToolDescriptionTranslator.NONE)),
                meterRegistry.getIfAvailable());
    }

    /**
     * 工具专用的向量库：{@code index} 要向量时才建，建不出来就启动失败。
     *
     * <p>不在默认档（regex）就返回 {@code null} 是关键：建它就要连库、就要 {@code create table}、
     * 就要一次 embedding 调用。不配向量检索的部署不该为此付任何代价——包括启动时多一张空表。
     *
     * <p>缺 embedding 时不降级（与 {@code claw4j.rag.enabled} 同一口径）：降级成"每次都搜不到"的
     * 空库，症状与"工具描述确实不匹配"分不开。
     *
     * @param toolSearch 检索配置
     * @param jdbc       JDBC 句柄
     * @param embeddings 向量模型
     * @param dimensions 向量维度
     * @return 工具向量库；这一档不用向量时为 {@code null}
     * @throws IllegalStateException 这一档要向量但缺依赖
     */
    private static VectorStore toolVectorStore(ToolSearchProperties toolSearch, ObjectProvider<JdbcTemplate> jdbc,
                                               ObjectProvider<EmbeddingModel> embeddings, int dimensions) {
        if (!toolSearch.index().needsVectorStore()) {
            return null;
        }
        JdbcTemplate template = jdbc.getIfAvailable();
        EmbeddingModel model = embeddings.getIfAvailable();
        if (template == null || model == null) {
            throw new IllegalStateException("claw4j.advisor.tool-search.index=" + toolSearch.index().name()
                    .toLowerCase(Locale.ROOT) + "，但缺 "
                    + (model == null ? "EmbeddingModel（配 claw4j.model.embedding）" : "JdbcTemplate（配数据源）")
                    + "：工具向量表 " + ToolVectorStore.qualifiedTable() + " 建不出来，检索会永远空手。"
                    + "补上依赖，或者把 index 改回 regex。");
        }
        return ToolVectorStore.create(template, model, dimensions);
    }

    /**
     * 工具描述的翻译器（票 11）：开关关着就返回那个什么都不做的。
     *
     * <p>为什么开中文化却没有 utility 链时**启动失败**而不是静默退回原文：那与
     * {@code claw4j.rag.enabled} 同一条口径——"我明明配了"不该变成一个查不出来的谎。
     * 反过来，翻译**调用失败**只退原文（运行期的事，不拦启动）。
     *
     * @param roles      按角色取模型的入口
     * @param properties 检索配置，读 {@code zh-description}
     * @param jdbc       译文表（V9）；没有就只缓存在进程内
     * @return 翻译器
     * @throws IllegalStateException 开了中文化但 utility 角色被关掉
     */
    @Bean
    @ConditionalOnMissingBean
    public ToolDescriptionTranslator toolDescriptionTranslator(ModelRoles roles, ToolSearchProperties properties,
                                                               ObjectProvider<JdbcTemplate> jdbc) {
        ToolSearchProperties.ZhDescription zh = properties.zhDescription();
        if (!zh.enabled()) {
            return ToolDescriptionTranslator.NONE;
        }
        if (!roles.enabled(ModelRole.utility)) {
            throw new IllegalStateException("claw4j.advisor.tool-search.zh-description.enabled=true，"
                    + "但 utility 角色被关掉了（claw4j.model.roles.utility 配了空串）：没有链可以翻译。"
                    + "要么把 utility 打开，要么把中文化关掉。");
        }
        return new ToolDescriptionTranslator(roles.forRole(ModelRole.utility), zh, jdbc.getIfAvailable());
    }

    /**
     * 检索工具的画像：全部（{@link ToolTier#all()}）。
     *
     * <p>它必须在每个画像里都出现：清单里其余工具都要检索才看得见，把检索工具自己挡掉之后，模型
     * 面前就是一个空清单，表现出来是「它什么都不肯做」。这也是 {@link ToolProfile#select} 那条
     * 「筛空即失败」兜住的情况——但能从源头避免就不该靠兜底。
     *
     * @return 检索工具的画像登记表
     */
    @Bean
    public ToolTierRegistry toolSearchTierRegistry() {
        return ToolTierRegistry.allProfilesFor(List.of(ToolSearch.TOOL_NAME));
    }

    /**
     * {@code intent} 工具的画像：全部。
     *
     * <p>它只读写自己那张表、只按调用者的身份，不碰业务数据，所以没有"哪档该看不见"的理由。
     * 真要收，用 {@code claw4j.tools.deny} 逐个部署收，而不是在这里分成几档。
     *
     * @return 意图工具的画像登记表
     */
    @Bean
    public ToolTierRegistry intentTierRegistry() {
        return ToolTierRegistry.allProfilesFor(
                List.of(io.github.claw4j.agent.intent.IntentTools.NAME));
    }

    /**
     * 哪些工具要人先批（票 05、10）：名单来自 {@code claw4j.approval.required-tools}，默认空。
     *
     * <p>配在配置里而不是只靠模块自己注册 bean：MCP 工具是配置装进来的，"这个要人批"也该能
     * 在同一个地方写。声明要审批的模块仍可覆盖这个 bean——{@code @ConditionalOnMissingBean}
     * 让"多装一个模块就起不来"这件事不发生。
     *
     * <p>校验放在 {@link ApprovalRequiredTools} 的紧凑构造器里：空白项被丢掉，重复项被合并。
     *
     * @param properties 审批配置
     * @return 要人批的工具名
     */
    @Bean
    @ConditionalOnMissingBean(ApprovalRequiredTools.class)
    public ApprovalRequiredTools approvalRequiredTools(ApprovalProperties properties) {
        return new ApprovalRequiredTools(new LinkedHashSet<>(properties.getRequiredTools()));
    }

    /**
     * 把容器里所有工具来源收成一个列表。
     *
     * <p>两种注册形态都要收：{@code ToolCallbackProvider} 导出「一组工具」，单个
     * {@code ToolCallback} 只导出「一个工具」。只收 provider 会让单工具形态静默不进清单——不报错、
     * 不告警，只是模型看不见那个工具。
     *
     * <p>委派那一层（{@code SubagentAutoConfiguration}）也用这一个方法给子 Agent 凑工具集：
     * 那里漏收一种形态的表现是「子 Agent 白名单点名了却说没有这个工具」。收工具只该有一处实现。
     *
     * <p>顺序不影响行为：工具按名字被模型和鉴权认领。重名不在这里去重——两个来源导出同名工具是
     * 配置错误，该在清单断言上红，而不是被这里悄悄吞掉一个。
     *
     * <p>计量、审计（P07）、trace（P14）都在这一层包：这是所有工具的唯一入口，父 Agent 与子 Agent
     * 都走它，包在这里就不会出现「某条路径上的工具调用没被记上」。观测注册表必填而不是
     * {@code ObjectProvider}：给它一个「没有就不画」的默认值，某条装配路径漏传参数时会静默少一段，
     * 而那种缺失在图上与「这个工具没被调」完全一样。
     *
     * @param callbacks 单个工具形态的来源
     * @param providers 成组工具形态的来源
     * @param registry 指标注册表，可以为 null
     * @param audit 审计接缝，可以为 null：没有装配持久化那一层时没有可写的落点，工具照常调用
     * @param observations 观测注册表；工具回调从中读这一次的调用编号（票 06）。没有就传
     *     {@link ObservationRegistry#NOOP}
     * @param profile 这个部署的工具策略（P09），必填：给它一个「不过滤」的默认值，等于让某条装配
     *     路径漏传参数时静默全开，而这条路径正是父子两个 Agent 共用的那一条
     * @param tierRegistries 各模块声明的档位登记表。查不到档位的工具会让这次收集直接失败
     * @return 筛过、包过的工具列表
     */
    public static List<ToolCallback> collectToolCallbacks(ObjectProvider<ToolCallback> callbacks,
                                                          ObjectProvider<ToolCallbackProvider> providers,
                                                          MeterRegistry registry,
                                                          ToolCallAudit audit,
                                                          ObservationRegistry observations,
                                                          ToolProfile profile,
                                                          List<ToolTierRegistry> tierRegistries) {
        return collectToolCallbacks(callbacks, providers, registry, audit, observations, profile,
                tierRegistries, ToolPolicyPipeline.none(), selection -> report(profile, selection));
    }
    /**
     * 同上，但把「这次筛完的结论」交给调用方处置。
     *
     * <p>多这个出口是因为清单变成每轮解析（票 03）：日志只能打一份，而「清单变了」与「每轮都
     * 一样」是两件不同的事。父链那条路按结论的签名去重（见 {@link #toolCatalog}），子链那条仍然
     * 每次委派报一次——它本来就是一个稀疏事件。
     *
     * @param callbacks 单个工具形态的来源
     * @param providers 成组工具形态的来源
     * @param registry 指标注册表，可以为 null
     * @param audit 审计接缝，可以为 null
     * @param observations 观测注册表；工具回调从中读这一次的调用编号（票 06）。没有就传
     *     {@link ObservationRegistry#NOOP}
     * @param profile 这个部署的工具策略（P09），必填
     * @param tierRegistries 各模块声明的档位登记表
     * @param onSelection 筛完之后的回调，拿得到留下了哪些、挡掉了哪些
     * @return 筛过、包过的工具列表
     */
    public static List<ToolCallback> collectToolCallbacks(ObjectProvider<ToolCallback> callbacks,
                                                          ObjectProvider<ToolCallbackProvider> providers,
                                                          MeterRegistry registry,
                                                          ToolCallAudit audit,
                                                          ObservationRegistry observations,
                                                          ToolProfile profile,
                                                          List<ToolTierRegistry> tierRegistries,
                                                          Consumer<ToolProfile.Selection> onSelection) {
        return collectToolCallbacks(callbacks, providers, registry, audit, observations, profile,
                tierRegistries, ToolPolicyPipeline.none(), onSelection);
    }

    /**
     * 同上，但在画像与全局白/黑之后再跑一条管线（ADR-0030 裁决二）。
     *
     * <p>管线里的层是"按这一轮谁在问、用的哪个模型"筛出来的（{@code ToolPolicyAssembler}），
     * 它们只能在画像的结果上继续减——这正是为什么它排在 {@code select} 之后、包装之前。
     * 排在包装之前是要紧的：被某层挡掉的工具不该连 {@code MeteredToolCallback} 都造出来。
     *
     * @param callbacks 单个工具形态的来源
     * @param providers 成组工具形态的来源
     * @param registry 指标注册表，可以为 null
     * @param audit 审计接缝，可以为 null
     * @param observations 观测注册表；工具回调从中读这一次的调用编号（票 06）
     * @param profile 画像与全局白/黑
     * @param tierRegistries 各模块声明的画像登记表
     * @param pipeline 在全局之后继续收窄的层；{@link ToolPolicyPipeline#none()} 表示没有
     * @param onSelection 画像那一步的结论回调
     * @return 筛过、包过的工具列表
     */
    public static List<ToolCallback> collectToolCallbacks(ObjectProvider<ToolCallback> callbacks,
                                                          ObjectProvider<ToolCallbackProvider> providers,
                                                          MeterRegistry registry,
                                                          ToolCallAudit audit,
                                                          ObservationRegistry observations,
                                                          ToolProfile profile,
                                                          List<ToolTierRegistry> tierRegistries,
                                                          ToolPolicyPipeline pipeline,
                                                          Consumer<ToolProfile.Selection> onSelection) {
        List<ToolCallback> collected = new ArrayList<>();
        callbacks.orderedStream().forEach(collected::add);
        // provider 的 getToolCallbacks() 每次调用都重新问一次来源：MCP 那一层是活视图，
        // 恢复之后出现的工具从这里进来（票 03）。这里不能缓存它的结果。
        //
        // 但台账（ToolCatalog）要跳过：它**是这条收集路径的产物**，只是顺带实现了 ToolCallbackProvider
        // （MCP server 那一头按 provider 取工具，见下面 toolCatalog 的注释）。把它也当成货源，就是把刚
        // 收好的那一份再收一遍——每个工具两份。父链看不出来（下游按名字建 map，重名互相覆盖），
        // 子链把清单直接交给 ChatClient，Spring AI 建注册表时校验名字唯一，于是"一委派就报工具重名
        // 冲突、起不来"（票 36）。不做按名字去重兜底：那会把"两个不同的工具撞了名"这种真配置错误
        // 一起吃掉，名单唯一性由 SubagentDelegationTest 钉住。
        providers.orderedStream()
                .filter(provider -> !(provider instanceof ToolCatalog))
                .forEach(provider -> collected.addAll(List.of(provider.getToolCallbacks())));

        // 先筛再包（P09）：被挡掉的工具不该连包装对象都造出来。筛的是名字，
        // 所以重名不会被这里合并——重名是配置错误，该在清单断言上红。
        ToolProfile.Selection selection = profile.select(
                collected.stream().map(callback -> callback.getToolDefinition().name()).toList(),
                tierRegistries);
        onSelection.accept(selection);

        // 逐层收窄：每一层只能在前一层的结果上减。真的删了东西的层才留一条审计（见 ToolPolicyPipeline）。
        ToolPolicyPipeline.Outcome narrowed = pipeline.apply(selection.kept());
        for (ToolPolicyPipeline.Step step : narrowed.steps()) {
            log.info("工具策略层 {}：排除 {}（deny {} / 不在 allow {}）",
                    step.label(), step.count(), step.denied(), step.notAllowed());
        }
        Set<String> kept = Set.copyOf(narrowed.kept());

        // 一律包一层：没有 registry 时它只记"这一轮调过哪些工具"，不报指标。
        // 语义缓存判断副作用靠的就是这份记录，所以它不能跟着 actuator 一起缺席。
        //
        // 已经包过的原样返回（票 19）：子链走的也是这条收集路径，而它拿到的 provider 交出来的
        // 工具**本身已经带一层包装**。再包一次会让同一次调用写两遍审计——第二遍被唯一键挡住，
        // 于是不报错、只是 duplicates 涨，而"每条子链调用都涨 2"从外面看像重放。
        return collected.stream()
                .filter(callback -> kept.contains(callback.getToolDefinition().name()))
                // 显式转型，否则 stream 的元素类型被推断成 MeteredToolCallback，
                // 与返回类型 List<ToolCallback> 对不上（它不是泛型类，推断不出父类型）。
                .map(callback -> alreadyMetered(callback)
                        ? callback
                        : (ToolCallback) new MeteredToolCallback(callback, registry, audit, observations))
                .toList();
    }

    /**
     * 这份清单里已经带过计量了吗（票 19）。
     *
     * <p>必须穿透装饰器：{@code Sanitizing(MeteredToolCallback(…))} 的最外层是净化器，
     * 只看最外层类型会漏，于是又包一层——同一次工具调用写两遍审计，第二遍被唯一键挡住，
     * 表现成 {@code duplicates} 每委派一次涨 2，不报错。
     *
     * @param callback 待收集的工具
     * @return 里外任意一层是 {@link MeteredToolCallback} 时为 true
     */
    private static boolean alreadyMetered(ToolCallback callback) {
        ToolCallback current = callback;
        while (current != null) {
            if (current instanceof MeteredToolCallback) {
                return true;
            }
            current = UntrustedToolCallback.unwrap(current);
        }
        return false;
    }

    /**
     * 给工具清单挂上部署方的观测器（票 02）。
     *
     * <p>套在<b>审批闸之内、计量之外</b>：被审批拒掉的调用不是「被调了」（审计里它是 {@code blocked}），
     * 而 listener 量到的一次调用应当含计量与审计那点开销。
     *
     * <p>{@code listener} 为 null 时原样返回同一个实例——没有 bean 就不该多一层对象，
     * 清单里还是原来那些东西（"零行为变化"这句话的判据就是这个 {@code isSameAs}）。
     *
     * <p>库的 listener 回调<b>不兜异常</b>：{@code beforeCall} 抛会阻止工具执行，{@code afterCall} 抛会
     * 丢掉一个已经成功的结果。所以能挂上来的只能是"自己绝不抛"的观测——这一点写在
     * {@code README-adding-capabilities.md} 那一节里。
     *
     * @param tools 收集好的工具
     * @param listener 部署方的观测器；为 null 时不加这一层
     * @return 套过观测器的清单
     */
    public static List<ToolCallback> withListener(List<ToolCallback> tools, ToolCallListener listener) {
        return listener == null ? tools : ToolCallListeners.wrapAll(tools, listener);
    }

    /**
     * 给声明了要人批的工具套一层闸（票 05）。
     *
     * <p>单独一个出口而不是塞进 {@code collectToolCallbacks} 的四个重载里：那四个重载有六个调用点，
     * 每处都要多传两个参数，而其中三个（例子、用例、探针）根本没有审批设施。这里是"收集完之后
     * 还要加什么"的位置，加别的东西也走同一处。
     *
     * <p>闸在 {@code MeteredToolCallback} 外层：被拦下的调用同样是一次"发生过的工具调用"，
     * 计数与审计该照常记——它与"模型没调这个工具"是两件事。
     *
     * @param tools 收集好的工具
     * @param approvals 审批，为 {@code null} 时原样返回
     * @param required 要人批的名单，为 {@code null} 或空时原样返回
     * @param audit 审计落点，可以为 {@code null}：带上它，执行那一行才会带 {@code approval_id}
     * @return 套过闸的清单
     */
    public static List<ToolCallback> withApprovalGate(List<ToolCallback> tools, Approvals approvals,
                                                      ApprovalRequiredTools required,
                                                      ToolCallAudit audit) {
        if (approvals == null || required == null || required.names().isEmpty()) {
            return tools;
        }
        return tools.stream()
                .map(callback -> required.needsApproval(callback.getToolDefinition().name())
                        ? (ToolCallback) new ApprovalRequiredToolCallback(callback, approvals, audit)
                        : callback)
                .toList();
    }

    /**
     * 档位与清单的落点留痕：出了问题第一个要回答的是「这个部署到底开了什么」。
     *
     * <p>只在真的挡掉东西时打 INFO。默认档下每次启动都刷一行「挡掉 0 个」，真正的告警会淹没在
     * 同一句话里。
     *
     * <p>{@code unused} 用 WARN 单独打：它既可能是「这个部署没装那个模块」（正常），也可能是
     * 「配置里拼错了」（不正常）。两者长得一样，所以列出来让人自己看，但不因此启动失败——裁剪
     * 部署时针对某个模块的 deny 条目本来就该落空。
     *
     * @param profile 生效的工具策略
     * @param selection 本次筛选的结果
     */
    private static void report(ToolProfile profile, ToolProfile.Selection selection) {
        if (selection.droppedAnything()) {
            log.info("工具画像 {}：清单 {} 个，挡掉 {} 个（画像 {} / allow {} / deny {}）",
                    profile.profile(), selection.kept().size(),
                    selection.byTier().size() + selection.byAllow().size() + selection.byDeny().size(),
                    selection.byTier(), selection.byAllow(), selection.byDeny());
        }
        if (!selection.widenBlocked().isEmpty()) {
            // 这是"allow 不放宽画像"那句的唯一可见出口：写进 allow 却因为画像里没有它而不生效时，
            // 不告警的话表现就是"我明明在 allow 里写了，它还是不在"——而下一步通常是去改 deny。
            log.warn("claw4j.tools.allow 里的 {} 不在当前画像 {} 里，因此没有生效。"
                    + "要让它们出现请写 claw4j.tools.alsoAllow（allow 只能在画像之内收窄），"
                    + "或者把 claw4j.tools.profile 调到包含它们的画像。",
                    selection.widenBlocked(), profile.profile());
        }
        if (!selection.unused().isEmpty()) {
            log.warn("claw4j.tools 的 allow / deny / alsoAllow 里提到了清单里不存在的工具 {}："
                    + "要么这个部署没装提供它的模块（正常），要么名字拼错了（不正常）——"
                    + "拼错的话那一条永远不生效。", selection.unused());
        }
    }

    /**
     * 这一轮里 MCP 那批工具叫什么。
     *
     * <p>{@code bundle-mcp} 要能只点名它们，靠登记表自己报来源，不靠名字猜。<b>每轮现算</b>，不在
     * 装配时算好存着：MCP 启动时连不上、之后重连是正常路径（{@code LiveMcpTiers} 就是为它建的），
     * 快照一份的话那批工具在重连后永远看不见，而"沙箱会话不写 {@code bundle-mcp} 就看不见 MCP 工具"
     * 这条也就不成立了。
     *
     * @param registries 当前登记着的工具来源
     * @return MCP 工具名的集合
     */
    private static Set<String> mcpToolNames(List<ToolTierRegistry> registries) {
        return registries.stream()
                .filter(registry -> "mcp".equals(registry.source()))
                .flatMap(registry -> registry.externalToolNames().stream())
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /**
     * 这次筛选的结论指纹：留下了哪些、被配置提到却不存在的是哪些。
     *
     * <p>用它去重是因为清单每轮解析（票 03）：内容一模一样时不该再打一遍日志，而内容变了
     * （MCP 恢复带进来一批工具、某个模块被裁掉）恰恰是要留一行的那件事。挡掉的原因不进指纹：
     * 同一批名字被挡掉，原因不会在两次解析之间变。
     *
     * @param selection 本次筛选的结果
     * @return 结论的指纹
     */
    private static String signatureOf(ToolProfile.Selection selection) {
        return String.join(",", selection.kept()) + "|"
                + String.join(",", selection.unused().stream().sorted().toList());
    }


    /**
     * 出站脱敏：order 排在工具循环外面（见 {@link AdvisorOrder#PII_REDACTION}），整通对话只在出站前
     * 做一次。它不认识任何具体通道，也不改调用方，只是多加一个 bean。
     *
     * @return 脱敏 Advisor
     */
    @Bean
    @ConditionalOnMissingBean(PiiRedactionAdvisor.class)
    public PiiRedactionAdvisor piiRedactionAdvisor() {
        return new PiiRedactionAdvisor();
    }

    /**
     * 请求与响应的整份 dump，默认什么都不打：框架实现里每个方法体都包在
     * {@code logger.isDebugEnabled()} 里（Spring AI {@code SimpleLoggerAdvisor}:94），INFO 级别下
     * 连字符串拼接都不发生。
     *
     * <p>order 用框架默认的 0（{@code SimpleLoggerAdvisor}:130），也就是排在工具循环内部、紧贴
     * 模型调用，看到的是每一轮真正发给模型的东西（含工具返回的行）与模型的原始回复。想改成
     * 「只看用户最终看到的那一份」，得排到脱敏外层（order 小于
     * {@link AdvisorOrder#PII_REDACTION}），代价是看不到工具往返。
     *
     * <p>打开它之前先想清楚 PII：它 dump 的是模型入口与出口的原文，而脱敏在它外层，所以日志里是
     * 未脱敏的手机号与原始数据行。这也意味着它必须留在 DEBUG：{@code logging.level.org.springframework.ai.chat.client.advisor}
     * 一旦在某个环境里被调到 DEBUG，会话明文就落在日志里了。
     *
     * @return 日志 Advisor
     */
    @Bean
    @ConditionalOnMissingBean(SimpleLoggerAdvisor.class)
    public SimpleLoggerAdvisor simpleLoggerAdvisor() {
        return new SimpleLoggerAdvisor();
    }

    /**
     * Agent 对外的门，通道只认这个类型（ADR-0010）。注册在这里意味着任何模块只要拿到 AgentPort
     * 就能驱动 Agent，不需要知道 ChatClient 的存在。
     *
     * @param chatClient 对话客户端
     * @param delivery 结果投递，可能不存在
     * @param scopes 键的分段规则，可能不存在
     * @param audit 审计接缝，可能不存在
     * @param properties agent 配置，取 lane 等待上限
     * @return 实现 {@link AgentPort} 与 {@link TaskLauncher} 的那个门
     */
    @Bean
    @ConditionalOnMissingBean(AgentPort.class)
    public AgentPort agentPort(ChatClient chatClient,
                               ObjectProvider<ConversationDelivery> delivery,
                               ObjectProvider<SessionScopeProperties> scopes,
                               ObjectProvider<ToolCallAudit> audit,
                               ObjectProvider<io.github.claw4j.agent.progress.ProgressCards> progressCards,
                               ObjectProvider<io.github.claw4j.agent.intent.StandingIntents> intents,
                               AgentProperties properties,
                               ToolCatalog catalog,
                               ModelProperties model,
                               Elevations elevations,
                               ObjectProvider<io.github.claw4j.domain.port.MessageAudit> messageAudit,
                               ObjectProvider<ObservationRegistry> observations,
                               ObjectProvider<io.micrometer.core.instrument.MeterRegistry> meters,
                               ObjectProvider<io.github.claw4j.observability.quality.QualityEvaluation> quality,
                               io.github.claw4j.governance.quota.QuotaProperties quotaProperties,
                               ObjectProvider<io.github.claw4j.domain.port.TokenBudget> tokenBudget,
                               ObjectProvider<io.github.claw4j.governance.audit.AuditLedger> auditLedger,
                               io.github.claw4j.agent.turn.TurnVisibilityProperties visibility,
                               ObjectProvider<TurnEventSink> turnEvents) {
        // 投递走 ObjectProvider 而不是直接注入：没配推送实现时它是缺席而不是失败，
        // 门照常住着，只是结果只从请求里回去（ADR-0027：没有一个可推的地址就不推）。
        //
        // 额度（ADR-0059）与那条判断不冲突：ADR-0027 决定五说的是"目标上的 token 额度"，
        // 目标那一层 2026-11-25 下线了，这里补的是**账号级**的每日上限，两件事不同名字不同归属。
        //
        // 额度这一层（ADR-0059）：账本由持久化那一侧提供（要库），缺席时一次都不查也不记；
        // 并发位是本进程的一个信号量，配 0 就是不限。
        io.github.claw4j.domain.port.TokenBudget budget = tokenBudget.getIfAvailable();
        io.github.claw4j.agent.turn.TokenQuota quota = budget == null ? null
                : new io.github.claw4j.agent.turn.TokenQuota(budget, meters.getIfAvailable());
        io.github.claw4j.agent.turn.TurnSlots slots =
                new io.github.claw4j.agent.turn.TurnSlots(quotaProperties.maxConcurrentTurns(),
                        meters.getIfAvailable());
        // span 由 Spring AI 的 observation 产出，门面不参与；但**首字延迟**只有这里量得到——
        // 流式的第一个字落在 SSE 写帧上，模型那段 span 量不到它。所以注册表还是要传。
        // 段（ADR-0026）也走 ObjectProvider，但它与 run 那一组不同进同出：
        // 段回答"这是哪一段对话"，而"这件事做完了没有"没有对应的存储。
        //
        // lane 不是可选项：它是"一段对话同时只有一轮在跑"那条正确性保证本身。
        // 不装配它，并发两条消息就会各跑各的，而失败长相是"模型偶尔会忘事"。
        return ChatClientAgentPort.builder(chatClient)
                .delivery(delivery.getIfAvailable())
                .scopes(scopes.getIfAvailable())
                .lane(new ConversationLane(properties.laneWait()))
                .audit(audit.getIfAvailable())
                .progressCards(progressCards.getIfAvailable())
                .intents(intents.getIfAvailable())
                .catalog(catalog)
                .providerKey(model.getPrimary())
                .elevations(elevations)
                // 提权切换要留痕（ADR-0068）：账本不在场（没装库）时退成 NONE——切换照常生效，
                // 只是没地方记。这一条不该让 /elevated 在那样的部署里不可用。
                .elevationAudit(auditLedger.getIfAvailable() == null
                        ? io.github.claw4j.governance.approval.ElevationAudit.NONE
                        : new io.github.claw4j.governance.approval.ElevatedAuditSink(
                                auditLedger.getIfAvailable()))
                // 墙钟：次数管不住的那一种（单次工具卡住）由它兜底。
                // 0 = 不设，见 AgentProperties#turnTimeout 的那段论证。
                .turnTimeout(properties.turnTimeout())
                // 审计归属（ADR-0037 票 01）：部署级 agent 名，没配目录时是内置人设。
                .agentId(properties.hasDirectory() && properties.defaultName() != null
                        ? properties.defaultName() : "builtin")
                // 消息审计（ADR-0037 票 04）：没开这一层时是空实现，入口那两行调用照常走。
                .messageAudit(messageAudit.getIfAvailable())
                // 流式的首字延迟（claw4j.stream）：模型 span 量不到用户等到第一个字的那段时间。
                .observations(observations.getIfAvailable(() -> ObservationRegistry.NOOP))
                // 标准指标 gen_ai.client.inference.time_to_first_chunk 要用它；没有就只记 span。
                .meters(meters.getIfAvailable())
                // 1% 采样的质量评估（票 16）：观测关着时它不存在，这时一句都不多问模型。
                .quality(quality.getIfAvailable())
                // 账号级 token 额度与全局并发位（ADR-0059）。两个都可能缺席：
                // 前者要库（没开持久化就没有账本），后者配 0 就是不限。
                .quota(quota)
                .slots(slots)
                // 推理事件从流式帧上取，那一帧只有这里拿得到（工具事件走观测，两处都在
                // 这个 bean 里装配，出口是同一个 TurnEventSink）。取不到就没人看，推理不发。
                .turnEvents(turnEvents.getIfAvailable())
                .visibility(visibility)
                .clock(Clock.systemUTC())
                .build();
    }
}
