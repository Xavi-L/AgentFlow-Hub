package com.agentflow.infra.llm;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Objects;

/** Provider-neutral, credential-free function tool definition for native tool calling. */
public record LlmToolDefinition(
        String name,
        String description,
        JsonNode inputSchema
) {
    public LlmToolDefinition {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("tool name must not be blank");
        }
        description = description == null ? "" : description;
        if (inputSchema == null || !inputSchema.isObject()) {
            throw new IllegalArgumentException("tool inputSchema must be a JSON object");
        }
        inputSchema = inputSchema.deepCopy();
    }

    @Override
    public JsonNode inputSchema() {
        return inputSchema.deepCopy();
    }
}
