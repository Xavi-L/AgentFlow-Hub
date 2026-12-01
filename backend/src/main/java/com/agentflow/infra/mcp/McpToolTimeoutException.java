package com.agentflow.infra.mcp;

/**
 * Clean transport-level timeout signal. Keeping it in {@code infra.mcp} lets the execution adapter
 * translate it into the platform {@code TOOL_TIMEOUT} contract without making the MCP transport
 * depend on {@code com.agentflow.tool}.
 */
public final class McpToolTimeoutException extends RuntimeException {

    public McpToolTimeoutException(String message) {
        super(message);
    }
}
