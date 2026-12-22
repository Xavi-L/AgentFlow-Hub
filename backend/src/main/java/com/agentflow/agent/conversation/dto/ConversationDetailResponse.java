package com.agentflow.agent.conversation.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;

/** Conversation metadata plus ordered turn summaries for the multi-turn run workspace. */
public record ConversationDetailResponse(
        String conversationId,
        String agentId,
        String title,
        String status,
        int turnCount,
        @JsonInclude(JsonInclude.Include.NON_NULL) String lastTaskId,
        boolean hasActiveTask,
        @JsonInclude(JsonInclude.Include.NON_NULL) String activeTaskId,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt,
        List<ConversationTurnResponse> turns
) {
    public ConversationDetailResponse {
        turns = List.copyOf(Objects.requireNonNull(turns, "turns must not be null"));
    }
}
