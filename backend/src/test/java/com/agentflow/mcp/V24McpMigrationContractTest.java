package com.agentflow.mcp;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

class V24McpMigrationContractTest {

    @Test
    void shouldCreateOnlyTheMcpServerTableWithTheRequiredColumnsAndConstraints() throws Exception {
        String sql = migrationSql();

        assertThat(count(sql, "CREATE TABLE")).isEqualTo(1);
        assertThat(sql).contains(
                "CREATE TABLE mcp_server",
                "id BIGINT PRIMARY KEY",
                "server_code VARCHAR(64) NOT NULL",
                "name VARCHAR(128) NOT NULL",
                "description TEXT NOT NULL DEFAULT ''",
                "transport_type VARCHAR(32) NOT NULL",
                "endpoint_url VARCHAR(512) NOT NULL",
                "auth_type VARCHAR(32) NOT NULL DEFAULT 'NONE'",
                "auth_header_name VARCHAR(64)",
                "secret_ref VARCHAR(128)",
                "timeout_ms INTEGER NOT NULL DEFAULT 5000",
                "max_tools INTEGER NOT NULL DEFAULT 32",
                "status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE'",
                "last_synced_at TIMESTAMPTZ",
                "last_sync_status VARCHAR(32)",
                "last_sync_error VARCHAR(500)",
                "created_by BIGINT NOT NULL",
                "created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP",
                "updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP",
                "deleted_at TIMESTAMPTZ"
        );
        assertThat(sql).contains(
                "CONSTRAINT uk_mcp_server_server_code UNIQUE (server_code)",
                "CONSTRAINT fk_mcp_server_created_by FOREIGN KEY (created_by) REFERENCES app_user (id)",
                "CONSTRAINT ck_mcp_server_server_code_format",
                "server_code ~ '^[a-z][a-z0-9_-]{1,63}$' AND strpos(server_code, '__') = 0",
                "CONSTRAINT ck_mcp_server_name_not_blank",
                "CONSTRAINT ck_mcp_server_transport_type",
                "transport_type IN ('STREAMABLE_HTTP')",
                "CONSTRAINT ck_mcp_server_endpoint_url_not_blank",
                "CONSTRAINT ck_mcp_server_auth_type",
                "auth_type IN ('NONE', 'BEARER_TOKEN', 'API_KEY_HEADER')",
                "CONSTRAINT ck_mcp_server_auth_consistency",
                "auth_type = 'NONE' AND auth_header_name IS NULL AND secret_ref IS NULL",
                "auth_type = 'BEARER_TOKEN' AND auth_header_name IS NULL",
                "auth_type = 'API_KEY_HEADER' AND auth_header_name IS NOT NULL",
                "CONSTRAINT ck_mcp_server_timeout_ms",
                "timeout_ms BETWEEN 500 AND 30000",
                "CONSTRAINT ck_mcp_server_max_tools",
                "max_tools BETWEEN 1 AND 100",
                "CONSTRAINT ck_mcp_server_status",
                "status IN ('ACTIVE', 'DISABLED')",
                "CONSTRAINT ck_mcp_server_last_sync_status",
                "last_sync_status IS NULL OR last_sync_status IN ('SUCCESS', 'PARTIAL', 'FAILED')"
        );
    }

    @Test
    void shouldCreateTheStatusIndexOnTheMcpServerTable() throws Exception {
        String sql = migrationSql();

        assertThat(sql).contains(
                "CREATE INDEX idx_mcp_server_status_created",
                "ON mcp_server (status, created_at DESC, id DESC) WHERE deleted_at IS NULL"
        );
    }

    @Test
    void shouldLinkToolDefinitionToMcpServerWithConsistencyAndUniqueRemoteToolConstraints() throws Exception {
        String sql = migrationSql();

        assertThat(sql).contains(
                "ALTER TABLE tool_definition",
                "ADD COLUMN mcp_server_id BIGINT",
                "CONSTRAINT fk_tool_definition_mcp_server",
                "FOREIGN KEY (mcp_server_id) REFERENCES mcp_server (id)",
                "CONSTRAINT ck_tool_definition_mcp_server_consistency",
                "(type = 'MCP' AND mcp_server_id IS NOT NULL)",
                "(type <> 'MCP' AND mcp_server_id IS NULL)",
                "CONSTRAINT ck_tool_definition_mcp_remote_tool_name",
                "config ? 'remoteToolName'",
                "jsonb_typeof(config -> 'remoteToolName') = 'string'",
                "char_length(btrim(config ->> 'remoteToolName')) > 0",
                "CREATE UNIQUE INDEX uk_tool_definition_mcp_remote_tool",
                "ON tool_definition (mcp_server_id, (config ->> 'remoteToolName'))",
                "WHERE type = 'MCP' AND deleted_at IS NULL",
                "CREATE INDEX idx_tool_definition_mcp_server",
                "ON tool_definition (mcp_server_id, created_at ASC, id ASC)",
                "WHERE mcp_server_id IS NOT NULL AND deleted_at IS NULL"
        );
    }

    @Test
    void shouldNotAlterUnrelatedTablesOrSeedArbitraryMcpServers() throws Exception {
        String sql = migrationSql();

        assertThat(sql).doesNotContain(
                "ALTER TABLE agent_task",
                "ALTER TABLE agent_app",
                "ALTER TABLE tool_call_log",
                "ALTER TABLE app_user",
                "CREATE TABLE app_user",
                "CREATE TABLE tool_definition",
                "CREATE TABLE tool_call_log",
                "DROP TABLE",
                "INSERT INTO mcp_server",
                "INSERT INTO tool_definition"
        );
    }

    private static String migrationSql() throws IOException {
        try (InputStream input = V24McpMigrationContractTest.class.getResourceAsStream(
                "/db/migration/V24__create_mcp_server_and_tool_link.sql"
        )) {
            if (input == null) {
                throw new IOException("V24 migration resource is missing");
            }
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static int count(String value, String needle) {
        int count = 0;
        int offset = 0;
        while ((offset = value.indexOf(needle, offset)) >= 0) {
            count++;
            offset += needle.length();
        }
        return count;
    }
}
