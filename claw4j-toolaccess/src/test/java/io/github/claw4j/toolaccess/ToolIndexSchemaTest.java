package io.github.claw4j.toolaccess;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@code claw4j_tool} 的 schema 名只有一处定义。
 *
 * <p>原来这里还有一条「工具索引的两份迁移在本模块的 jar 里」（ADR-0055 判据二）。2026-12-05 把
 * 十二份迁移合并成全库一份基线（{@code claw4j-agent/…/V1__schema.sql}）之后，DDL 不再按模块分家，
 * 那条判据随之撤销；「schema 真的建出来了」改由 {@code BuildContractTest} 在真库上断（它本来
 * 就断六个 schema 与关键表）。这一条留着的还是原来那件事：名字只准有一处定义。
 */
class ToolIndexSchemaTest {

    @Test
    @DisplayName("schema 名只有一个定义，取值是 claw4j_tool")
    void theSchemaNameIsDefinedOnce() {
        assertThat(ToolVectorStore.SCHEMA).isEqualTo("claw4j_tool");
        assertThat(ToolVectorStore.qualifiedTable()).isEqualTo("claw4j_tool.tool_index");
    }
}
