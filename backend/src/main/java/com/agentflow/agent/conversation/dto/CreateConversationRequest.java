package com.agentflow.agent.conversation.dto;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

/** Optional title on conversation creation; owner and agentId always come from JWT + route. */
@JsonDeserialize(using = CreateConversationRequestDeserializer.class)
public record CreateConversationRequest(String title) {
    public CreateConversationRequest() {
        this(null);
    }
}
