package io.github.claw4j.rag;

import io.github.claw4j.rag.config.RagProperties;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.ai.vectorstore.observation.AbstractObservationVectorStore;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.core.JdbcTemplate;

import java.lang.reflect.Field;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 向量库接的是容器里那个观测注册表（ADR-0063）。
 *
 * <p>为什么专门一条：这个参数缺了不会报错，检索照样能用，只是 trace 上少一段。同一个错在
 * embedding 上已经犯过一次（{@code EmbeddingObservationTest} 的注释留着现场），所以这里不靠
 * "看代码有没有写"，靠断言建出来的对象上装的是什么。
 *
 * <p>框架没给 getter，只能照字段名反射读。字段改名那天这条会红——那正是它该红的时候：
 * 说明升级把这一层换了实现，需要有人重新确认观测还在。
 */
class RagObservationTest {

    @Test
    @DisplayName("VectorStore 建出来接的是容器里的注册表，不是框架默认的 NOOP")
    void vectorStoreUsesTheApplicationRegistry() throws Exception {
        ObservationRegistry registry = ObservationRegistry.create();
        StaticListableBeanFactory beans = new StaticListableBeanFactory(Map.of("observations", registry));

        VectorStore store = new RagAutoConfiguration(properties()).knowledgeVectorStore(
                mock(JdbcTemplate.class), mock(EmbeddingModel.class), 1024,
                beans.getBeanProvider(ObservationRegistry.class));

        assertThat(observationRegistryOf(store))
                .as("默认值是 ObservationRegistry.NOOP：一条 span、一个指标都不会产出，而且不报错")
                .isSameAs(registry);
    }

    @Test
    @DisplayName("没有注册表时退回 NOOP，不抛")
    void missingRegistryFallsBackToNoop() throws Exception {
        StaticListableBeanFactory beans = new StaticListableBeanFactory(Map.of());

        VectorStore store = new RagAutoConfiguration(properties()).knowledgeVectorStore(
                mock(JdbcTemplate.class), mock(EmbeddingModel.class), 1024,
                beans.getBeanProvider(ObservationRegistry.class));

        assertThat(observationRegistryOf(store)).isSameAs(ObservationRegistry.NOOP);
    }

    /**
     * 一份能通过构造校验的配置：开了知识库就必须有目录，否则连对象都建不出来。
     *
     * @return 指到临时目录的配置
     */
    private static RagProperties properties() {
        return new RagProperties("/tmp", null, null, null, null, null, null, null, null, null, null);
    }

    /**
     * 反射读框架私有的那一份注册表。
     *
     * <p>它长在 {@link AbstractObservationVectorStore} 上，子类不再声明，所以按父类取。
     *
     * @param store 建出来的向量库
     * @return 它持有的观测注册表
     */
    private static ObservationRegistry observationRegistryOf(VectorStore store) throws Exception {
        Field field = AbstractObservationVectorStore.class.getDeclaredField("observationRegistry");
        field.setAccessible(true);
        return (ObservationRegistry) field.get(store);
    }
}
