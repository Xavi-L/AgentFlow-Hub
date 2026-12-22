package com.agentflow.agent.task.dto;

import com.agentflow.agent.task.model.AgentTask;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.OffsetDateTime;

/** Compact historical list entry, with no dependency on live Agent/resource tables. */
public record AgentTaskSummaryResponse(
        String taskId, String agentId, String status, String phase, String terminationReason,
        String userInput, OffsetDateTime createdAt, OffsetDateTime updatedAt, OffsetDateTime completedAt,
        @JsonInclude(JsonInclude.Include.NON_NULL) TaskConversationResponse conversation
) {
    public AgentTaskSummaryResponse(
            String taskId, String agentId, String status, String phase, String terminationReason,
            String userInput, OffsetDateTime createdAt, OffsetDateTime updatedAt, OffsetDateTime completedAt
    ) {
        this(taskId, agentId, status, phase, terminationReason, userInput, createdAt, updatedAt, completedAt, null);
    }

    public static AgentTaskSummaryResponse from(AgentTask task) {
        return new AgentTaskSummaryResponse(
                task.getId().toString(), task.getAgentId().toString(), task.getStatus(), task.getPhase(),
                task.getTerminationReason(), task.getUserInput(), task.getCreatedAt(), task.getUpdatedAt(),
                task.getCompletedAt(), TaskConversationResponse.from(task)
        );
    }
}
