package com.agentflow.agent.approval.dto;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.OffsetDateTime;
import java.util.Objects;

/** Safe public summary of a pending approval embedded in Task responses while WAITING_APPROVAL. */
public record PendingApprovalSummary(
        String approvalId,
        String stepId,
        String toolId,
        String toolCode,
        String toolName,
        String sideEffectClass,
        JsonNode argumentsSnapshot,
        String status,
        OffsetDateTime expiresAt,
        OffsetDateTime createdAt
) {
    public PendingApprovalSummary {
        argumentsSnapshot = Objects.requireNonNull(argumentsSnapshot, "argumentsSnapshot must not be null").deepCopy();
    }

    @Override
    public JsonNode argumentsSnapshot() {
        return argumentsSnapshot.deepCopy();
    }
}
