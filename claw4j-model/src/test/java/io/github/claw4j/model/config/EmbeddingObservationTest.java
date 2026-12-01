package io.github.claw4j.model.config;

import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 向量模型有没有接上观测（票 01）。
 *
 * <p>为什么值得一条用例：这里一直是「代码有、没接上」——模型自己 new，builder 上
 * {@code observationRegistry(...)} 从来没调过，所以 Jaeger 里一条 embedding span 都没有，
 * 而看门狗的人以为「向量这一层没耗时」。接与不接，差的就是一行参数，但差了之后
 * 「检索为什么慢」永远只能靠猜。
 *
 * <p>断言用的是反射：{@code OpenAiEmbeddingModel} 只暴露构造器与
 * {@code setObservationConvention}，没有读注册表的方法。这里要的恰恰是「容器里那个注册表
 * 有没有被递进去」，没有公开 API 可判；宁可反射，也不要写一条「构造成功就算过」的假绿。
 */
class EmbeddingObservationTest {

    private static final ApplicationContextRunner RUNNER = new ApplicationContextRunner()
            // 只装向量那一个不够：ModelProperties 由 ModelConfiguration 提供，而向量模型的 bean 方法
            // 要从它里面取 qwen 那一家的凭据。
            .withConfiguration(AutoConfigurations.of(ModelConfiguration.class,
                    EmbeddingAutoConfiguration.class))
            .withPropertyValues(
                    // 句柄是 secret:qwen_api_key，真值按环境变量写法查（SecretResolver#environmentName）
                    "QWEN_API_KEY=test-key",
                    "claw4j.model.primary=qwen",
                    "claw4j.model.providers.qwen.api=openai-completions",
                    "claw4j.model.providers.qwen.base-url=http://127.0.0.1:9/v1",
                    "claw4j.model.providers.qwen.api-keys[0]=secret:qwen_api_key",
                    "claw4j.model.providers.qwen.models[0].id=qwen-plus",
                    "claw4j.model.providers.qwen.models[0].context-window=131072");

    @Test
    @DisplayName("容器里那个观测注册表被递进了向量模型：否则一条 embedding span 都不会有")
    void embeddingModelTakesTheRegistryFromTheContainer() {
        ObservationRegistry registry = ObservationRegistry.create();

        RUNNER.withBean(ObservationRegistry.class, () -> registry).run(context -> {
            assertThat(context).hasNotFailed();
            EmbeddingModel model = context.getBean(EmbeddingModel.class);
            // 外面那层是分批闸，里面才是真正发请求、也真正产 span 的那个模型。
            Object delegate = ReflectionTestUtils.getField(model, "delegate");
            assertThat(ReflectionTestUtils.getField(delegate, "observationRegistry"))
                    .as("没递进去时这里是 ObservationRegistry.NOOP，embedding span 一条都不产")
                    .isSameAs(registry);
        });
    }

    @Test
    @DisplayName("容器里没有注册表时照常装配：观测是可选的一层，不该成为起不来的原因")
    void missingRegistryDoesNotBreakTheWireUp() {
        RUNNER.run(context -> {
            assertThat(context).hasNotFailed();
            EmbeddingModel model = context.getBean(EmbeddingModel.class);
            Object delegate = ReflectionTestUtils.getField(model, "delegate");
            assertThat(ReflectionTestUtils.getField(delegate, "observationRegistry"))
                    .as("没有就退成 NOOP，不是 null——null 会在第一次 embed 时炸")
                    .isSameAs(ObservationRegistry.NOOP);
        });
    }
}
