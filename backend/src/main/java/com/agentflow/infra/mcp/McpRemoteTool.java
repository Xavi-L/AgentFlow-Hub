package com.agentflow.infra.mcp;

import com.fasterxml.jackson.databind.JsonNode;

/** A read-only projection of a single remote {@code tools/list} entry. */
public record McpRemoteTool(
        String name,
        String title,
        String description,
        JsonNode inputSchema,
        boolean readOnlyHint,
        boolean destructiveHint
) {
}
