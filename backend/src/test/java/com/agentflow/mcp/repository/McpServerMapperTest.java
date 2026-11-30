package com.agentflow.mcp.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.agentflow.mcp.model.McpServer;
import com.agentflow.mcp.model.McpToolCountsRow;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.mapping.ParameterMapping;
import org.apache.ibatis.mapping.ResultMapping;
import org.apache.ibatis.mapping.SqlCommandType;
import org.junit.jupiter.api.Test;

class McpServerMapperTest {

    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-11-30T10:00:00Z");

    @Test
    void shouldInsertEveryServerColumnOneToOne() {
        MybatisConfiguration configuration = configuration();
        MappedStatement statement = configuration.getMappedStatement(
                McpServerMapper.class.getName() + ".insertServer"
        );
        BoundSql sql = statement.getBoundSql(server());

        assertThat(statement.getSqlCommandType()).isEqualTo(SqlCommandType.INSERT);
        assertThat(sql.getSql()).contains(
                "INSERT INTO mcp_server",
                "server_code",
                "transport_type",
                "endpoint_url",
                "auth_type",
                "auth_header_name",
                "secret_ref",
                "timeout_ms",
                "max_tools",
                "last_synced_at",
                "last_sync_status",
                "last_sync_error",
                "created_by",
                "created_at",
                "updated_at",
                "deleted_at"
        );
        assertThat(sql.getParameterMappings()).extracting(ParameterMapping::getProperty)
                .containsExactly(
                        "id",
                        "serverCode",
                        "name",
                        "description",
                        "transportType",
                        "endpointUrl",
                        "authType",
                        "authHeaderName",
                        "secretRef",
                        "timeoutMs",
                        "maxTools",
                        "status",
                        "lastSyncedAt",
                        "lastSyncStatus",
                        "lastSyncError",
                        "createdBy",
                        "createdAt",
                        "updatedAt",
                        "deletedAt"
                );
    }

    @Test
    void shouldScopeVisibleLookupsToNonDeletedRows() {
        MybatisConfiguration configuration = configuration();
        MappedStatement statement = configuration.getMappedStatement(
                McpServerMapper.class.getName() + ".selectVisibleById"
        );
        BoundSql sql = statement.getBoundSql(Map.of("id", 1L));

        assertThat(sql.getSql()).contains(
                "FROM mcp_server",
                "WHERE id = ?",
                "deleted_at IS NULL"
        );
        assertThat(sql.getParameterMappings()).extracting(ParameterMapping::getProperty)
                .containsExactly("id");
        assertThat(statement.getResultMaps().getFirst().getType()).isEqualTo(McpServer.class);
        assertThat(statement.getResultMaps().getFirst().getResultMappings())
                .extracting(ResultMapping::getProperty)
                .contains(
                        "id",
                        "serverCode",
                        "name",
                        "description",
                        "transportType",
                        "endpointUrl",
                        "authType",
                        "authHeaderName",
                        "secretRef",
                        "timeoutMs",
                        "maxTools",
                        "status",
                        "lastSyncedAt",
                        "lastSyncStatus",
                        "lastSyncError",
                        "createdBy",
                        "createdAt",
                        "updatedAt",
                        "deletedAt"
                );
    }

    @Test
    void shouldLockTheVisibleServerRowForUpdate() {
        MybatisConfiguration configuration = configuration();
        String sql = configuration.getMappedStatement(
                McpServerMapper.class.getName() + ".selectVisibleByIdForUpdate"
        ).getBoundSql(Map.of("id", 1L)).getSql();

        assertThat(sql).contains("WHERE id = ?", "deleted_at IS NULL", "FOR UPDATE");
    }

    @Test
    void shouldResolveVisibleServerByImmutableCode() {
        MybatisConfiguration configuration = configuration();
        String sql = configuration.getMappedStatement(
                McpServerMapper.class.getName() + ".selectVisibleByServerCode"
        ).getBoundSql(Map.of("serverCode", "payment-mcp")).getSql();

        assertThat(sql).contains(
                "FROM mcp_server",
                "WHERE server_code = ?",
                "deleted_at IS NULL"
        );
    }

    @Test
    void shouldApplyOptionalStatusAndKeywordFiltersToCounts() {
        MybatisConfiguration configuration = configuration();
        String statementId = McpServerMapper.class.getName() + ".countVisible";

        BoundSql filtered = configuration.getMappedStatement(statementId).getBoundSql(Map.of(
                "status", "ACTIVE",
                "keyword", "pay"
        ));
        assertThat(filtered.getSql()).contains(
                "FROM mcp_server",
                "WHERE deleted_at IS NULL",
                "status = ?",
                "server_code ILIKE '%' || ? || '%'",
                "name ILIKE '%' || ? || '%'"
        );

        Map<String, Object> noFilters = new HashMap<>();
        noFilters.put("status", null);
        noFilters.put("keyword", null);
        String unfiltered = configuration.getMappedStatement(statementId)
                .getBoundSql(noFilters)
                .getSql();
        assertThat(unfiltered).doesNotContain("status = ?", "ILIKE");
    }

    @Test
    void shouldOrderPagesByNewestFirstAndApplyLimitOffset() {
        MybatisConfiguration configuration = configuration();
        BoundSql sql = configuration.getMappedStatement(
                McpServerMapper.class.getName() + ".selectPageVisible"
        ).getBoundSql(Map.of(
                "status", "ACTIVE",
                "keyword", "pay",
                "limit", 20,
                "offset", 40
        ));

        assertThat(sql.getSql()).contains(
                "WHERE deleted_at IS NULL",
                "status = ?",
                "server_code ILIKE",
                "ORDER BY created_at DESC, id DESC",
                "LIMIT ? OFFSET ?"
        );
        assertThat(sql.getParameterMappings()).extracting(ParameterMapping::getProperty)
                .contains("status", "keyword", "limit", "offset");
    }

    @Test
    void shouldUpdateOnlyMutableConfigColumns() {
        MybatisConfiguration configuration = configuration();
        MappedStatement statement = configuration.getMappedStatement(
                McpServerMapper.class.getName() + ".updateConfig"
        );
        BoundSql sql = statement.getBoundSql(server());

        assertThat(statement.getSqlCommandType()).isEqualTo(SqlCommandType.UPDATE);
        assertThat(sql.getSql()).contains(
                "UPDATE mcp_server",
                "SET name = ?",
                "description = ?",
                "endpoint_url = ?",
                "auth_type = ?",
                "auth_header_name = ?",
                "secret_ref = ?",
                "timeout_ms = ?",
                "max_tools = ?",
                "updated_at = ?",
                "WHERE id = ?",
                "deleted_at IS NULL"
        );
        assertThat(sql.getSql()).doesNotContain("server_code =", "created_by =");
    }

    @Test
    void shouldUpdateStatusAndSyncOutcomeWithinTheVisibleScope() {
        MybatisConfiguration configuration = configuration();

        BoundSql status = configuration.getMappedStatement(
                McpServerMapper.class.getName() + ".updateStatus"
        ).getBoundSql(Map.of("id", 1L, "status", "DISABLED", "updatedAt", NOW));
        assertThat(status.getSql()).contains(
                "UPDATE mcp_server",
                "SET status = ?",
                "updated_at = ?",
                "WHERE id = ?",
                "deleted_at IS NULL"
        );

        BoundSql outcome = configuration.getMappedStatement(
                McpServerMapper.class.getName() + ".updateSyncOutcome"
        ).getBoundSql(Map.of(
                "id", 1L,
                "lastSyncedAt", NOW,
                "lastSyncStatus", "SUCCESS",
                "lastSyncError", "",
                "updatedAt", NOW
        ));
        assertThat(outcome.getSql()).contains(
                "SET last_synced_at = ?",
                "last_sync_status = ?",
                "last_sync_error = ?",
                "updated_at = ?",
                "WHERE id = ?",
                "deleted_at IS NULL"
        );
    }

    @Test
    void shouldAggregateMcpToolCountsByVisibleServerIds() {
        MybatisConfiguration configuration = configuration();
        MappedStatement statement = configuration.getMappedStatement(
                McpServerMapper.class.getName() + ".selectToolCountsByServerIds"
        );
        BoundSql sql = statement.getBoundSql(Map.of("serverIds", List.of(1L, 2L)));

        assertThat(sql.getSql()).contains(
                "FROM tool_definition",
                "type = 'MCP'",
                "deleted_at IS NULL",
                "mcp_server_id IN",
                "GROUP BY mcp_server_id",
                "status = 'ACTIVE'",
                "status = 'DISABLED'",
                "schemaDrifted",
                "remoteMissing",
                "COALESCE"
        );
        assertThat(sql.getParameterMappings()).hasSize(2);
        assertThat(statement.getResultMaps().getFirst().getType())
                .isEqualTo(McpToolCountsRow.class);
        assertThat(statement.getResultMaps().getFirst().getResultMappings())
                .extracting(ResultMapping::getProperty)
                .contains("mcpServerId", "total", "active", "disabled", "drifted", "missing");
    }

    private static MybatisConfiguration configuration() {
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.addMapper(McpServerMapper.class);
        return configuration;
    }

    private static McpServer server() {
        McpServer server = new McpServer();
        server.setId(900000000000000001L);
        server.setServerCode("payment-mcp");
        server.setName("Payment MCP");
        server.setDescription("Payment tool server");
        server.setTransportType("STREAMABLE_HTTP");
        server.setEndpointUrl("https://mcp.example.com/mcp");
        server.setAuthType("BEARER_TOKEN");
        server.setSecretRef("agentflow.mcp.secrets.payment");
        server.setTimeoutMs(5000);
        server.setMaxTools(32);
        server.setStatus("ACTIVE");
        server.setLastSyncedAt(NOW);
        server.setLastSyncStatus("SUCCESS");
        server.setLastSyncError(null);
        server.setCreatedBy(101L);
        server.setCreatedAt(NOW);
        server.setUpdatedAt(NOW);
        server.setDeletedAt(null);
        return server;
    }
}
