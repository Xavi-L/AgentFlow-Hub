package com.agentflow.agent.conversation.dto;

import com.agentflow.agent.conversation.model.AgentConversation;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.OffsetDateTime;

/** Compact owner-scoped conversation summary returned by list, create, and update APIs. */
public record ConversationSummaryResponse(
        String conversationId,
        String agentId,
        String title,
        String status,
        int turnCount,
        @JsonInclude(JsonInclude.Include.NON_NULL) String lastTaskId,
        boolean hasActiveTask,
        @JsonInclude(JsonInclude.Include.NON_NULL) String activeTaskId,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt
) {
    public static ConversationSummaryResponse from(AgentConversation conversation, Long activeTaskId) {
        return new ConversationSummaryResponse(
                conversation.getId().toString(),
                conversation.getAgentId().toString(),
                conversation.getTitle(),
                conversation.getStatus(),
                conversation.getTurnCount() == null ? 0 : conversation.getTurnCount(),
                conversation.getLastTaskId() == null ? null : conversation.getLastTaskId().toString(),
                activeTaskId != null,
                activeTaskId == null ? null : activeTaskId.toString(),
                conversation.getCreatedAt(),
                conversation.getUpdatedAt()
        );
    }
}
