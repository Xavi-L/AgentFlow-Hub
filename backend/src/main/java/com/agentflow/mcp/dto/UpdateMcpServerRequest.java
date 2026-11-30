package com.agentflow.mcp.dto;

/**
 * Request body for updating a controlled MCP server. {@code serverCode} is immutable; supplying a
 * different value is rejected with {@code MCP_SERVER_CODE_IMMUTABLE}.
 */
public record UpdateMcpServerRequest(
        String serverCode,
        String name,
        String description,
        String transportType,
        String endpointUrl,
        String authType,
        String authHeaderName,
        String secretRef,
        Integer timeoutMs,
        Integer maxTools
) {
}
