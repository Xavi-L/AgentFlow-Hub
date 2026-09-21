package com.agentflow.agent.trace.dto;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.OffsetDateTime;

/** Export copy only. Source is the sanitized, authoritative historical Task/Trace projection. */
public record TaskEpisodeResponse(String schemaVersion, String sourceTaskId, String sourceTraceHash,
        OffsetDateTime exportedAt, JsonNode completeness, JsonNode source) {
    public TaskEpisodeResponse {
        completeness = completeness.deepCopy();
        source = source.deepCopy();
    }
    @Override public JsonNode completeness() { return completeness.deepCopy(); }
    @Override public JsonNode source() { return source.deepCopy(); }
}
