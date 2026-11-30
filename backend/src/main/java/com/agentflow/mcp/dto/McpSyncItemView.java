package com.agentflow.mcp.dto;

/** Per-tool outcome of a single MCP synchronization run. */
public record McpSyncItemView(
        String remoteToolName,
        String toolId,
        String toolCode,
        String action,
        String status,
        Boolean readonly,
        Boolean schemaDrifted,
        String reason
) {
}
