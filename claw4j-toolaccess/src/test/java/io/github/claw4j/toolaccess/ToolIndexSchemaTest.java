package io.github.claw4j.toolaccess;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.InputStream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code claw4j_tool} 这份 schema 归本模块，判据是两条：迁移在本模块的 jar 里、
 * schema 名只有一处定义。
 *
 * <p>为什么值得单独一条用例：迁移搬没搬过来，编译不会告诉你，启动也不会——本模块的测试
 * classpath 上只有自己，`getResource` 拿到 null 就是没搬。而真跑起来时 Flyway 是跨 jar
 * 汇总的，迁留在 agent 里照样能跑，症状要到「谁改了维度只改一处」那天才出现（ADR-0055 判据二）。
 */
class ToolIndexSchemaTest {

    @Test
    @DisplayName("工具索引的两份迁移在本模块的 classpath 上")
    void theToolSchemaMigrationsShipWithThisModule() {
        assertThat(resource("/db/migration/V7__tool_index.sql"))
                .as("V7 建 claw4j_tool 的 schema，它决定 PgVectorStore 建表之前 schema 在不在")
                .isNotNull();
        assertThat(resource("/db/migration/V8__tool_description.sql"))
                .as("V8 是工具译文的落表，与 V7 同属 claw4j_tool")
                .isNotNull();
    }

    @Test
    @DisplayName("schema 名只有一个定义，取值是 claw4j_tool")
    void theSchemaNameIsDefinedOnce() {
        assertThat(ToolVectorStore.SCHEMA).isEqualTo("claw4j_tool");
        assertThat(ToolVectorStore.qualifiedTable()).isEqualTo("claw4j_tool.tool_index");
    }

    private static InputStream resource(String path) {
        return ToolIndexSchemaTest.class.getResourceAsStream(path);
    }
}
