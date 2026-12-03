package io.github.claw4j.app;

import io.github.claw4j.observability.ObservabilityProperties;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 默认值这一层（ADR-0066 票 04、ADR-0067）。
 *
 * <p>判据只有一句：默认部署起来之后，能力**在**，而不是「配了但没生效」。
 * 读的是仓库里那份 application.yml，不是手搓的属性——那正是要验的东西。
 */
class ConfigDefaultsTest {

    private static final ConfigurableEnvironment ENV = load("application.yml");

    private static final ConfigurableEnvironment LOCAL = load("application-local.yml.example");

    @Test
    @DisplayName("exec.mode 默认 ask：命中白名单就跑，未命中的问人")
    void execModeDefaultsToAsk() {
        assertThat(property("claw4j.tools.exec.mode"))
                .as("默认 full 等于审批这套设施在默认部署里一次都不生效")
                .isEqualTo("ask");
    }

    @Test
    @DisplayName("工具画像默认 messaging：能问能查、碰不到机器")
    void toolsProfileDefaultsToMessaging() {
        assertThat(property("claw4j.tools.profile"))
                .as("默认 full 让模型看得见 Bash 与写文件，而这两样是最容易被顺手用的")
                .isEqualTo("messaging");
    }

    @Test
    @DisplayName("额度默认 200000：一天几十轮正常对话的量级")
    void quotaDefaultsToPerDayLimit() {
        assertThat(property("claw4j.quota.tokens-per-user-per-day"))
                .as("0 表示不限，等于额度这一层默认不存在")
                .isEqualTo("200000");
    }

    @Test
    @DisplayName("观测默认就往 4318 导：不带参数起实例也有 trace")
    void observabilityExportsByDefault() {
        ObservabilityProperties properties = bind(ENV);

        assertThat(properties.enabled()).isTrue();
        assertThat(properties.exporting()).isTrue();
        assertThat(properties.tracesEndpoint()).isEqualTo("http://localhost:4318/v1/traces");
    }

    @Test
    @DisplayName("Langfuse 开关默认开，但没有 key 仍然不导")
    void langfuseOnByDefaultButNeedsKeys() {
        ObservabilityProperties properties = bind(ENV);

        assertThat(properties.langfuse().enabled())
                .as("开关默认开，缺的是凭据——这两件事要分得开")
                .isTrue();
        assertThat(properties.langfuse().exporting())
                .as("key 是账号凭据，不进仓库：没有就一条都不导")
                .isFalse();
        assertThat(properties.langfuse().missing()).isEqualTo("public-key、secret-key");
    }

    @Test
    @DisplayName("提示词存档默认开")
    void promptArchiveOnByDefault() {
        assertThat(property("claw4j.prompt-archive.enabled"))
                .as("表里存的是业务正文，要合规关掉的部署显式关")
                .isEqualTo("true");
    }

    @Test
    @DisplayName("文件写入默认开")
    void fileWriteOnByDefault() {
        assertThat(property("claw4j.tools.files.write-enabled")).isEqualTo("true");
    }

    @Test
    @DisplayName("知识库默认开，目录指向仓库里的示例语料")
    void ragOnByDefault() {
        assertThat(property("claw4j.rag.enabled")).isEqualTo("true");
        assertThat(property("claw4j.rag.directory"))
                .as("开着就必须能用：目录要在，否则起不来")
                .isEqualTo("examples/knowledge");
    }

    @Test
    @DisplayName("提权：默认开着，但谁都不许——full 的语义就是「这一段不再问人」")
    void elevatedAdmitsNobodyByDefault() {
        assertThat(property("claw4j.tools.elevated.enabled")).isEqualTo("true");
        assertThat(list("claw4j.tools.elevated.allow-from"))
                .as("空名单 = 谁都不许。写成 * 等于审批这一层可以被使用者自己关掉")
                .isEmpty();
    }

    @Test
    @DisplayName("local 模板把名单写成 *：演示要能撞见提权这一档")
    void localTemplateAllowsWildcardElevation() {
        assertThat(Binder.get(LOCAL).bind("claw4j.tools.elevated.allow-from",
                        Bindable.listOf(String.class))
                .orElse(List.of()))
                .as("全局默认收成空名单之后，本地那份必须显式写回来，否则 /elevated 一律被拒")
                .containsExactly("*");
    }

    @Test
    @DisplayName("沙箱默认 all：命令进容器")
    void sandboxOnByDefault() {
        assertThat(property("claw4j.tools.sandbox.mode"))
                .as("合法值只有 off / non-main / all：写 on 会在绑定期直接失败")
                .isEqualTo("all");
    }

    @Test
    @DisplayName("local 模板把工具画像写成 full：本机要看得见 Bash 与写文件")
    void localTemplateShowsEveryTool() {
        assertThat(Binder.get(LOCAL).bind("claw4j.tools.profile", String.class).orElse(null))
                .as("跟着全局默认走 messaging 的话，本地演示里模型看不见 Bash")
                .isEqualTo("full");
    }

    private static String property(String key) {
        return ENV.getProperty(key);
    }

    private static List<String> list(String key) {
        return Binder.get(ENV).bind(key, Bindable.listOf(String.class)).orElse(List.of());
    }

    private static ObservabilityProperties bind(ConfigurableEnvironment environment) {
        return Binder.get(environment)
                .bind("claw4j.observability", Bindable.of(ObservabilityProperties.class))
                .orElseThrow(() -> new AssertionError("claw4j.observability 一段都绑不上"));
    }

    /**
     * 读一份 yml 并包成 Environment。
     *
     * <p>摘掉进程环境变量：验的是仓库里那份 yml 配成什么，不能被 shell 里的 .env 影响。
     */
    private static ConfigurableEnvironment load(String resource) {
        ConfigurableEnvironment environment = new StandardEnvironment();
        environment.getPropertySources()
                .remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        try {
            new YamlPropertySourceLoader().load(resource, new ClassPathResource(resource))
                    .forEach(environment.getPropertySources()::addLast);
        }
        catch (IOException failure) {
            throw new UncheckedIOException("读不到 " + resource, failure);
        }
        return environment;
    }
}
