package com.agentflow.mcp.dto;

/** Request body for registering a controlled MCP server. */
public record CreateMcpServerRequest(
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
