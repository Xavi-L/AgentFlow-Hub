package com.agentflow.agent.conversation.dto;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

/** Partial update request for conversation title and/or status (ACTIVE | ARCHIVED). */
@JsonDeserialize(using = UpdateConversationRequestDeserializer.class)
public record UpdateConversationRequest(
        boolean titlePresent,
        String title,
        boolean statusPresent,
        String status
) {
}
