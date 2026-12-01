package io.github.claw4j.agent.observability;

import io.opentelemetry.sdk.trace.SdkTracerProvider;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.ArrayList;
import java.util.List;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 控制台 span 出口（票 01）。
 *
 * <p>验的是三件互相独立的事：这个出口算不算一个出口（provider 建不建）、span 结束时有没有真打一行、
 * 开关关掉之后是不是一条都不剩。三件分开写，是因为它们的坏法不一样——条件写窄了是「有 traceId 没 span」，
 * 出口没挂上的是「provider 在、控制台空」，开关没接的是「关了还在打」。
 *
 * <p>捕获用的是 JUL 的 {@link Handler}：官方 exporter 走的是 {@code java.util.logging}，
 * 不是 SLF4J，所以断言点在它的 logger 上，不在 logback 的 appender 上。
 */
class ConsoleSpanExportTest {

    /** 官方 exporter 打日志用的那个 JUL logger，名字就是它的类名。 */
    private static final String EXPORTER_LOGGER = "io.opentelemetry.exporter.logging.LoggingSpanExporter";

    /** 观测开着、不配任何远端端点 —— 本机排障最常见的起法。 */
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(ObservabilityAutoConfiguration.class))
            .withPropertyValues("claw4j.observability.enabled=true");

    @Test
    @DisplayName("只开控制台、一个远端都不配：provider 照样建，否则连 traceId 都进不了 MDC")
    void consoleOnlyDeploymentStillBuildsAProvider() {
        runner.run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context)
                    .as("控制台也是一个出口：条件只认远端的话，这种部署的 provider 根本不存在")
                    .hasSingleBean(SdkTracerProvider.class);
        });
    }

    @Test
    @DisplayName("span 结束时往控制台打一行，且那一行里带得出 span 名")
    void everySpanEndsUpInTheConsoleExporter() {
        List<String> lines = new ArrayList<>();
        Logger logger = Logger.getLogger(EXPORTER_LOGGER);
        boolean parents = logger.getUseParentHandlers();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                lines.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        logger.addHandler(handler);
        // 不摘父 handler 的话，同一行还会经 root 走 JUL 的 ConsoleHandler，测试输出里一屏噪声。
        logger.setUseParentHandlers(false);
        try {
            runner.run(context -> {
                SdkTracerProvider provider = context.getBean(SdkTracerProvider.class);
                provider.get("test").spanBuilder("demo-span").startSpan().end();
            });
        }
        finally {
            logger.removeHandler(handler);
            logger.setUseParentHandlers(parents);
        }

        assertThat(lines)
                .as("没有这一条，控制台上看到的只有业务日志，谁慢、调了什么一概看不出")
                .anySatisfy(line -> assertThat(line).contains("demo-span"));
    }

    @Test
    @DisplayName("console-spans=false：既不打行，也不建 provider")
    void consoleSpansCanBeTurnedOff() {
        List<String> lines = new ArrayList<>();
        Logger logger = Logger.getLogger(EXPORTER_LOGGER);
        boolean parents = logger.getUseParentHandlers();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                lines.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        logger.addHandler(handler);
        logger.setUseParentHandlers(false);
        try {
            runner.withPropertyValues("claw4j.observability.console-spans=false").run(context -> {
                assertThat(context)
                        .as("关掉之后一个出口都没有，provider 就不该建")
                        .doesNotHaveBean(SdkTracerProvider.class);
            });
        }
        finally {
            logger.removeHandler(handler);
            logger.setUseParentHandlers(parents);
        }

        assertThat(lines).as("开关说了不打，就一条都不能有").isEmpty();
    }
}
