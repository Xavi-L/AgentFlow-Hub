package com.agentflow.mcp.dto;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.OffsetDateTime;

/** Safe ADMIN-facing projection of a synchronized MCP tool definition. */
public record McpToolView(
        String id,
        String mcpServerId,
        String toolCode,
        String name,
        String description,
        String type,
        String remoteToolName,
        String status,
        boolean readonly,
        boolean schemaDrifted,
        boolean remoteMissing,
        String implementationVersion,
        String remoteSchemaHash,
        String pendingRemoteSchemaHash,
        JsonNode inputSchema,
        JsonNode pendingRemoteSchema,
        String pendingRemoteDescription,
        int timeoutMs,
        int retryCount,
        OffsetDateTime lastSyncedAt,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt
) {
}
