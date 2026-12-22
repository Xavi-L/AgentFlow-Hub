package com.agentflow.agent.task.service;

/** Internal creation command; V41 maps the authenticated owner and HTTP Idempotency-Key. */
public record CreateAgentTaskCommand(
        long userId,
        long agentId,
        String clientRequestId,
        String userInput,
        Long configVersionId,
        Long conversationId
) {
    public CreateAgentTaskCommand(long userId, long agentId, String clientRequestId, String userInput) {
        this(userId, agentId, clientRequestId, userInput, null, null);
    }

    public CreateAgentTaskCommand(
            long userId,
            long agentId,
            String clientRequestId,
            String userInput,
            Long configVersionId
    ) {
        this(userId, agentId, clientRequestId, userInput, configVersionId, null);
    }
}
