-- V1.0-A: controlled MCP server registry and tool_definition linkage.
-- V1-V23 are immutable. This migration only adds the mcp_server table, links
-- tool_definition to it, and adds integrity constraints/indexes. No MCP server
-- rows are seeded; every server is registered by an ADMIN at runtime.

CREATE TABLE mcp_server (
    id BIGINT PRIMARY KEY,
    server_code VARCHAR(64) NOT NULL,
    name VARCHAR(128) NOT NULL,
    description TEXT NOT NULL DEFAULT '',
    transport_type VARCHAR(32) NOT NULL,
    endpoint_url VARCHAR(512) NOT NULL,
    auth_type VARCHAR(32) NOT NULL DEFAULT 'NONE',
    auth_header_name VARCHAR(64),
    secret_ref VARCHAR(128),
    timeout_ms INTEGER NOT NULL DEFAULT 5000,
    max_tools INTEGER NOT NULL DEFAULT 32,
    status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
    last_synced_at TIMESTAMPTZ,
    last_sync_status VARCHAR(32),
    last_sync_error VARCHAR(500),
    created_by BIGINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    updated_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    deleted_at TIMESTAMPTZ,

    CONSTRAINT uk_mcp_server_server_code UNIQUE (server_code),
    CONSTRAINT fk_mcp_server_created_by FOREIGN KEY (created_by) REFERENCES app_user (id),
    CONSTRAINT ck_mcp_server_server_code_format
        CHECK (server_code ~ '^[a-z][a-z0-9_-]{1,63}$' AND strpos(server_code, '__') = 0),
    CONSTRAINT ck_mcp_server_name_not_blank
        CHECK (char_length(btrim(name)) > 0),
    CONSTRAINT ck_mcp_server_transport_type
        CHECK (transport_type IN ('STREAMABLE_HTTP')),
    CONSTRAINT ck_mcp_server_endpoint_url_not_blank
        CHECK (char_length(btrim(endpoint_url)) > 0),
    CONSTRAINT ck_mcp_server_auth_type
        CHECK (auth_type IN ('NONE', 'BEARER_TOKEN', 'API_KEY_HEADER')),
    CONSTRAINT ck_mcp_server_auth_consistency CHECK (
        (auth_type = 'NONE' AND auth_header_name IS NULL AND secret_ref IS NULL)
        OR (auth_type = 'BEARER_TOKEN' AND auth_header_name IS NULL
            AND secret_ref IS NOT NULL AND char_length(btrim(secret_ref)) > 0)
        OR (auth_type = 'API_KEY_HEADER' AND auth_header_name IS NOT NULL
            AND char_length(btrim(auth_header_name)) > 0
            AND secret_ref IS NOT NULL AND char_length(btrim(secret_ref)) > 0)
    ),
    CONSTRAINT ck_mcp_server_timeout_ms
        CHECK (timeout_ms BETWEEN 500 AND 30000),
    CONSTRAINT ck_mcp_server_max_tools
        CHECK (max_tools BETWEEN 1 AND 100),
    CONSTRAINT ck_mcp_server_status
        CHECK (status IN ('ACTIVE', 'DISABLED')),
    CONSTRAINT ck_mcp_server_last_sync_status
        CHECK (last_sync_status IS NULL OR last_sync_status IN ('SUCCESS', 'PARTIAL', 'FAILED'))
);

CREATE INDEX idx_mcp_server_status_created
    ON mcp_server (status, created_at DESC, id DESC) WHERE deleted_at IS NULL;

ALTER TABLE tool_definition
    ADD COLUMN mcp_server_id BIGINT,
    ADD CONSTRAINT fk_tool_definition_mcp_server
        FOREIGN KEY (mcp_server_id) REFERENCES mcp_server (id),
    ADD CONSTRAINT ck_tool_definition_mcp_server_consistency CHECK (
        (type = 'MCP' AND mcp_server_id IS NOT NULL)
        OR (type <> 'MCP' AND mcp_server_id IS NULL)
    ),
    ADD CONSTRAINT ck_tool_definition_mcp_remote_tool_name CHECK (
        type <> 'MCP'
        OR (
            config ? 'remoteToolName'
            AND jsonb_typeof(config -> 'remoteToolName') = 'string'
            AND char_length(btrim(config ->> 'remoteToolName')) > 0
        )
    );

CREATE UNIQUE INDEX uk_tool_definition_mcp_remote_tool
    ON tool_definition (mcp_server_id, (config ->> 'remoteToolName'))
    WHERE type = 'MCP' AND deleted_at IS NULL;

CREATE INDEX idx_tool_definition_mcp_server
    ON tool_definition (mcp_server_id, created_at ASC, id ASC)
    WHERE mcp_server_id IS NOT NULL AND deleted_at IS NULL;
