package com.agentflow.mcp.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.agentflow.mcp.model.McpToolDefinitionRow;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import java.time.OffsetDateTime;
import java.util.Map;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.mapping.ParameterMapping;
import org.apache.ibatis.mapping.ResultMapping;
import org.apache.ibatis.mapping.SqlCommandType;
import org.junit.jupiter.api.Test;

class McpToolDefinitionMapperTest {

    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-11-30T10:00:00Z");

    @Test
    void shouldInsertMcpRowsWithJsonbCastsAndServerLink() {
        MybatisConfiguration configuration = configuration();
        MappedStatement statement = configuration.getMappedStatement(
                McpToolDefinitionMapper.class.getName() + ".insertMcpTool"
        );
        BoundSql sql = statement.getBoundSql(row());

        assertThat(statement.getSqlCommandType()).isEqualTo(SqlCommandType.INSERT);
        assertThat(sql.getSql()).contains(
                "INSERT INTO tool_definition",
                "mcp_server_id",
                "tool_code",
                "input_schema",
                "output_schema",
                "config",
                "retry_count",
                "permission_level",
                "?::jsonb"
        );
        assertThat(sql.getParameterMappings()).extracting(ParameterMapping::getProperty)
                .containsExactly(
                        "id",
                        "mcpServerId",
                        "toolCode",
                        "name",
                        "description",
                        "type",
                        "inputSchemaJson",
                        "outputSchemaJson",
                        "configJson",
                        "timeoutMs",
                        "retryCount",
                        "requiresConfirmation",
                        "permissionLevel",
                        "status",
                        "createdAt",
                        "updatedAt",
                        "deletedAt"
                );
    }

    @Test
    void shouldListOnlyVisibleMcpRowsForTheServerInStableOrder() {
        MybatisConfiguration configuration = configuration();
        MappedStatement statement = configuration.getMappedStatement(
                McpToolDefinitionMapper.class.getName() + ".selectVisibleByServerId"
        );
        BoundSql sql = statement.getBoundSql(Map.of("serverId", 1L));

        assertThat(sql.getSql()).contains(
                "FROM tool_definition",
                "WHERE mcp_server_id = ?",
                "type = 'MCP'",
                "deleted_at IS NULL",
                "ORDER BY created_at ASC, id ASC"
        );
        assertThat(sql.getParameterMappings()).extracting(ParameterMapping::getProperty)
                .containsExactly("serverId");
        assertThat(statement.getResultMaps().getFirst().getType())
                .isEqualTo(McpToolDefinitionRow.class);
        assertThat(statement.getResultMaps().getFirst().getResultMappings())
                .extracting(ResultMapping::getProperty)
                .contains(
                        "id",
                        "mcpServerId",
                        "toolCode",
                        "name",
                        "description",
                        "type",
                        "inputSchemaJson",
                        "outputSchemaJson",
                        "configJson",
                        "timeoutMs",
                        "retryCount",
                        "requiresConfirmation",
                        "permissionLevel",
                        "status",
                        "createdAt",
                        "updatedAt",
                        "deletedAt"
                );
    }

    @Test
    void shouldReadVisibleRowsByIdAndLockForUpdate() {
        MybatisConfiguration configuration = configuration();

        String byId = configuration.getMappedStatement(
                McpToolDefinitionMapper.class.getName() + ".selectVisibleById"
        ).getBoundSql(Map.of("id", 1L)).getSql();
        assertThat(byId).contains("WHERE id = ?", "deleted_at IS NULL");

        String forUpdate = configuration.getMappedStatement(
                McpToolDefinitionMapper.class.getName() + ".selectVisibleByIdForUpdate"
        ).getBoundSql(Map.of("id", 1L)).getSql();
        assertThat(forUpdate).contains("WHERE id = ?", "deleted_at IS NULL", "FOR UPDATE");
    }

    @Test
    void shouldResolveVisibleRowByToolCode() {
        MybatisConfiguration configuration = configuration();
        String sql = configuration.getMappedStatement(
                McpToolDefinitionMapper.class.getName() + ".selectVisibleByToolCode"
        ).getBoundSql(Map.of(
                "toolCode",
                "mcp__payment-mcp__payment_channel_status_query"
        )).getSql();

        assertThat(sql).contains("FROM tool_definition", "WHERE tool_code = ?", "deleted_at IS NULL");
    }

    @Test
    void shouldUpdateOnlySyncStateColumnsAndJsonbConfig() {
        MybatisConfiguration configuration = configuration();
        MappedStatement statement = configuration.getMappedStatement(
                McpToolDefinitionMapper.class.getName() + ".updateMcpToolSyncState"
        );
        BoundSql sql = statement.getBoundSql(Map.of(
                "id", 1L,
                "name", "Payment Channel Status Query",
                "configJson", "{\"remoteToolName\":\"payment_channel_status_query\"}",
                "timeoutMs", 5000,
                "status", "DISABLED",
                "updatedAt", NOW
        ));

        assertThat(statement.getSqlCommandType()).isEqualTo(SqlCommandType.UPDATE);
        assertThat(sql.getSql()).contains(
                "UPDATE tool_definition",
                "SET name = ?",
                "config = ?::jsonb",
                "timeout_ms = ?",
                "status = ?",
                "updated_at = ?",
                "WHERE id = ?",
                "deleted_at IS NULL"
        );
        assertThat(sql.getSql()).doesNotContain("input_schema =", "description =");
    }

    @Test
    void shouldUpdateStatusWithinTheVisibleScope() {
        MybatisConfiguration configuration = configuration();
        String sql = configuration.getMappedStatement(
                McpToolDefinitionMapper.class.getName() + ".updateMcpToolStatus"
        ).getBoundSql(Map.of("id", 1L, "status", "ACTIVE", "updatedAt", NOW)).getSql();

        assertThat(sql).contains(
                "UPDATE tool_definition",
                "SET status = ?",
                "updated_at = ?",
                "WHERE id = ?",
                "deleted_at IS NULL"
        );
    }

    @Test
    void shouldAdoptPendingSchemaOnlyThroughAcceptDrift() {
        MybatisConfiguration configuration = configuration();
        MappedStatement statement = configuration.getMappedStatement(
                McpToolDefinitionMapper.class.getName() + ".updateMcpToolAcceptDrift"
        );
        BoundSql sql = statement.getBoundSql(Map.of(
                "id", 1L,
                "description", "New remote description",
                "inputSchemaJson", "{\"type\":\"object\",\"properties\":{}}",
                "configJson", "{\"remoteToolName\":\"payment_channel_status_query\"}",
                "status", "DISABLED",
                "updatedAt", NOW
        ));

        assertThat(sql.getSql()).contains(
                "UPDATE tool_definition",
                "SET description = ?",
                "input_schema = ?::jsonb",
                "config = ?::jsonb",
                "status = ?",
                "updated_at = ?",
                "WHERE id = ?",
                "deleted_at IS NULL"
        );
    }

    private static MybatisConfiguration configuration() {
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.addMapper(McpToolDefinitionMapper.class);
        return configuration;
    }

    private static McpToolDefinitionRow row() {
        McpToolDefinitionRow row = new McpToolDefinitionRow();
        row.setId(910000000000000001L);
        row.setMcpServerId(900000000000000001L);
        row.setToolCode("mcp__payment-mcp__payment_channel_status_query");
        row.setName("Payment Channel Status Query");
        row.setDescription("Read-only channel health query");
        row.setType("MCP");
        row.setInputSchemaJson("{\"type\":\"object\",\"properties\":{}}");
        row.setOutputSchemaJson(null);
        row.setConfigJson("{\"remoteToolName\":\"payment_channel_status_query\"}");
        row.setTimeoutMs(5000);
        row.setRetryCount(0);
        row.setRequiresConfirmation(false);
        row.setPermissionLevel("MEDIUM");
        row.setStatus("DISABLED");
        row.setCreatedAt(NOW);
        row.setUpdatedAt(NOW);
        row.setDeletedAt(null);
        return row;
    }
}
