package com.agentflow.infra.mcp;

/**
 * Outbound authentication material for a single MCP sync request. The secret is only a reference
 * name; the resolved value never leaves {@link McpSecretResolver} + the in-memory HTTP header.
 */
public record McpEndpointAuth(String authType, String authHeaderName, String secretRef) {

    public static McpEndpointAuth none() {
        return new McpEndpointAuth("NONE", null, null);
    }
}
