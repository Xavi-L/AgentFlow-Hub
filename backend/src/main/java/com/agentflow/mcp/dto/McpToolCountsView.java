package com.agentflow.mcp.dto;

/** Aggregated MCP tool audit counts exposed on a server view. */
public record McpToolCountsView(
        long total,
        long active,
        long disabled,
        long drifted,
        long missing
) {
    private static final McpToolCountsView EMPTY = new McpToolCountsView(0, 0, 0, 0, 0);

    public static McpToolCountsView empty() {
        return EMPTY;
    }
}
