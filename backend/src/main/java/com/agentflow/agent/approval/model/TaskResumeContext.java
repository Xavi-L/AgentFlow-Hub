package com.agentflow.agent.approval.model;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Objects;

/** Resumption context loaded by {@code TaskRunner} when claiming a task after approval decision. */
public record TaskResumeContext(
        long approvalId,
        ApprovalStatus decision,
        String decisionComment,
        long stepId,
        long toolId,
        String toolCode,
        String inputSchemaHash,
        JsonNode argumentsSnapshot,
        String argumentsHash,
        ApprovalResumeCheckpoint checkpoint
) {
    public TaskResumeContext {
        if (approvalId <= 0 || stepId <= 0 || toolId <= 0) {
            throw new IllegalArgumentException("approvalId, stepId, and toolId must be positive");
        }
        Objects.requireNonNull(decision, "decision must not be null");
        if (decision != ApprovalStatus.APPROVED && decision != ApprovalStatus.REJECTED) {
            throw new IllegalArgumentException("resume decision must be APPROVED or REJECTED");
        }
        Objects.requireNonNull(toolCode, "toolCode must not be null");
        Objects.requireNonNull(inputSchemaHash, "inputSchemaHash must not be null");
        argumentsSnapshot = Objects.requireNonNull(argumentsSnapshot, "argumentsSnapshot must not be null").deepCopy();
        Objects.requireNonNull(argumentsHash, "argumentsHash must not be null");
        Objects.requireNonNull(checkpoint, "checkpoint must not be null");
    }

    @Override
    public JsonNode argumentsSnapshot() {
        return argumentsSnapshot.deepCopy();
    }
}
