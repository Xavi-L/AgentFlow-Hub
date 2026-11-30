package com.agentflow.mcp.dto;

import java.time.OffsetDateTime;

/**
 * Safe ADMIN-facing projection of an MCP server. It never includes the resolved {@code secretRef}
 * value or any raw credential; only the {@code hasSecretRef} existence flag is exposed.
 */
public record McpServerView(
        String id,
        String serverCode,
        String name,
        String description,
        String transportType,
        String endpointUrl,
        String authType,
        String authHeaderName,
        boolean hasSecretRef,
        int timeoutMs,
        int maxTools,
        String status,
        OffsetDateTime lastSyncedAt,
        String lastSyncStatus,
        String lastSyncError,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt,
        McpToolCountsView toolCounts
) {
}
