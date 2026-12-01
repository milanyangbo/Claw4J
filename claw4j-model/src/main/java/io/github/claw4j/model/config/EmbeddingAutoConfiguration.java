package io.github.claw4j.model.config;

import com.openai.client.OpenAIClient;
import com.openai.client.OpenAIClientImpl;
import com.openai.core.ClientOptions;
import com.openai.credential.BearerTokenCredential;
import io.github.claw4j.model.usage.BatchingEmbeddingModel;
import io.github.claw4j.secret.PropertySecretResolver;
import io.github.claw4j.secret.SecretResolver;
import io.micrometer.observation.ObservationRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.document.MetadataMode;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingModel;
import org.springframework.ai.openai.OpenAiEmbeddingOptions;
import org.springframework.ai.openai.http.okhttp.SpringAiOpenAiHttpClient;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.core.env.Environment;

/**
 * 向量模型：一个部署只有一份，缓存的与知识库的消费者共用。
 *
 * <p>独立于缓存（P10）：不带 {@code claw4j.advisor.cache.enabled} 这个条件。语义缓存是省钱开关、
 * 知识库是功能，两者的变更节奏不同——绑在一起的话，关掉缓存会连带让知识库起不来。
 * 条件只剩"配了通义 key"，两个消费者各用各的。
 *
 * <p>只有通义这一家：DeepSeek 没有 embedding 接口，所以向量能力跟着
 * {@code providers} 里 name=qwen 那一条的凭据走，不新增配置、也不新增一把钥匙。
 *
 * <p>用 {@code OpenAiEmbeddingModel}：通义提供的是 OpenAI 兼容端点
 * （{@code /compatible-mode/v1}），与 {@code qwenChatModel} 同一个接缝。
 */
@AutoConfiguration
@ConditionalOnClass({EmbeddingModel.class, OpenAIClient.class})
@Conditional(QwenModelCondition.class)
@EnableConfigurationProperties(EmbeddingProperties.class)
public class EmbeddingAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(EmbeddingAutoConfiguration.class);

    /**
     * 向量模型。
     *
     * <p>{@code metadataMode} 必须显式给：Builder 上它没有默认值，不给就是 NPE，而那个 NPE
     * 出现在第一次 {@code embed} 调用时，看起来像"通义挂了"。
     *
     * <p>重试关掉：缓存那边算不出向量就退化成"没命中"，知识库那边索引失败会在启动时明确报错
     * ——两处都不需要在这里重试三轮，那只是拖慢一次提问。
     *
     * <p>外面套一层 {@link BatchingEmbeddingModel}：单请求条数上限（通义 10 条）是模型的性质，
     * 而每个调用方都按"一次要一批"来写（向量库入库、切块器算句子组都是这样）。上限放在这里，
     * 调用方就不必各写一遍——漏一处就是 400，轻则整篇降级切块，重则索引启动失败。
     *
     * @param model       模型配置，取通义的凭据、端点与超时
     * @param embedding   向量模型名与维度
     * @param environment 用来解析密钥占位符
     * @param observations 观测注册表；可为空，空时不给观察员（等于这条调用不出 span）
     * @return 走 OpenAI 兼容端点、且每请求不超过上限的向量模型
     */
    @Bean
    @ConditionalOnMissingBean(EmbeddingModel.class)
    public EmbeddingModel embeddingModel(ModelProperties model, EmbeddingProperties embedding,
                                        Environment environment,
                                        ObjectProvider<ObservationRegistry> observations) {
        ModelProperties.Provider qwen = model.require(QwenModelCondition.PROVIDER);
        SecretResolver secrets = PropertySecretResolver.of(environment::getProperty);
        SpringAiOpenAiHttpClient httpClient = SpringAiOpenAiHttpClient.builder()
                .timeout(qwen.getReadTimeout())
                .build();
        ClientOptions options = ClientOptions.builder()
                .baseUrl(qwen.getBaseUrl())
                // 与聊天模型同一个接缝：每次请求现取，真值不进 ClientOptions（P08）。
                .credential(BearerTokenCredential.create(() -> qwen.apiKey().render(secrets)))
                .httpClient(httpClient)
                .timeout(qwen.getReadTimeout())
                .maxRetries(0)
                .checkJacksonVersionCompatibility(false)
                .build();
        OpenAIClient client = new OpenAIClientImpl(options);

        log.info("已装配向量模型：baseUrl={}, model={}, dimensions={}, 凭据={}（缓存与知识库共用）",
                qwen.getBaseUrl(), embedding.model(), embedding.dimensions(),
                qwen.apiKey().text());

        return new BatchingEmbeddingModel(OpenAiEmbeddingModel.builder()
                .openAiClient(client)
                .metadataMode(MetadataMode.EMBED)
                // 不给观察员就没有 embedding span（票 01 之前一直是这样）。这一层是现成的：
                // Spring AI 自己会写模型名与 token 用量，我们只负责把注册表递进去。
                .observationRegistry(observations.getIfAvailable(() -> ObservationRegistry.NOOP))
                .options(OpenAiEmbeddingOptions.builder()
                        .model(embedding.model())
                        .dimensions(embedding.dimensions())
                        .build())
                .build());
    }
}
