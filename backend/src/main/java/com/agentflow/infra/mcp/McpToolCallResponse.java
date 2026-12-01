package com.agentflow.infra.mcp;

import com.fasterxml.jackson.databind.JsonNode;

/** Safe in-memory projection of an MCP {@code tools/call} result. */
public record McpToolCallResponse(boolean isError, JsonNode content, JsonNode structuredContent) {

    public McpToolCallResponse {
        content = content == null ? null : content.deepCopy();
        structuredContent = structuredContent == null ? null : structuredContent.deepCopy();
    }

    @Override
    public JsonNode content() {
        return content == null ? null : content.deepCopy();
    }

    @Override
    public JsonNode structuredContent() {
        return structuredContent == null ? null : structuredContent.deepCopy();
    }
}
