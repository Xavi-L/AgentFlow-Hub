package com.agentflow.agent.conversation.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.OffsetDateTime;
import java.util.Objects;

/** Ordered task summary belonging to one turn of a conversation; full Trace stays on /tasks/{taskId}/trace. */
public record ConversationTurnResponse(
        String taskId,
        int turnIndex,
        String status,
        @JsonInclude(JsonInclude.Include.NON_NULL) String phase,
        @JsonInclude(JsonInclude.Include.NON_NULL) String terminationReason,
        String userInput,
        @JsonInclude(JsonInclude.Include.NON_NULL) String finalAnswer,
        JsonNode citations,
        @JsonInclude(JsonInclude.Include.NON_NULL) String errorCode,
        @JsonInclude(JsonInclude.Include.NON_NULL) String errorMessage,
        OffsetDateTime createdAt,
        @JsonInclude(JsonInclude.Include.NON_NULL) OffsetDateTime completedAt
) {
    public ConversationTurnResponse {
        citations = Objects.requireNonNull(citations, "citations must not be null").deepCopy();
    }

    @Override
    public JsonNode citations() {
        return citations.deepCopy();
    }
}
