package com.agentflow.agent.approval.dto;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.OffsetDateTime;
import java.util.Objects;

/** Safe public representation of one approval request returned by GET/POST /api/v1/approvals. */
public record ApprovalResponse(
        String approvalId,
        String taskId,
        String stepId,
        String toolId,
        String toolCode,
        String toolName,
        String sideEffectClass,
        JsonNode argumentsSnapshot,
        String argumentsHash,
        String policyCheckLogId,
        String status,
        String decisionBy,
        String decisionComment,
        OffsetDateTime decidedAt,
        OffsetDateTime expiresAt,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt
) {
    public ApprovalResponse {
        argumentsSnapshot = Objects.requireNonNull(argumentsSnapshot, "argumentsSnapshot must not be null").deepCopy();
    }

    @Override
    public JsonNode argumentsSnapshot() {
        return argumentsSnapshot.deepCopy();
    }
}
