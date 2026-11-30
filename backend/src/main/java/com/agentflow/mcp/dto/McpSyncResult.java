package com.agentflow.mcp.dto;

import java.time.OffsetDateTime;
import java.util.List;

/** Summary and per-tool outcomes of one MCP synchronization run. */
public record McpSyncResult(
        OffsetDateTime syncedAt,
        String syncStatus,
        int discoveredCount,
        int createdCount,
        int updatedCount,
        int unchangedCount,
        int driftedCount,
        int skippedCount,
        int missingCount,
        List<McpSyncItemView> items
) {
    public McpSyncResult {
        items = items == null ? List.of() : List.copyOf(items);
    }
}
