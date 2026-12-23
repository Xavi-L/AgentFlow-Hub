package com.agentflow.agent.approval.model;

import com.agentflow.tool.policy.ToolPolicyEvaluation;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Objects;

/** Suspension payload returned by {@code AgentEngine} to {@code TaskRunner} on REQUIRE_APPROVAL. */
public record ApprovalSuspension(
        long stepId,
        long toolId,
        String toolCode,
        String toolName,
        String sideEffectClass,
        String inputSchemaHash,
        JsonNode argumentsSnapshot,
        String argumentsHash,
        ToolPolicyEvaluation policyEvaluation,
        ApprovalResumeCheckpoint resumeCheckpoint
) {
    public ApprovalSuspension {
        if (stepId <= 0 || toolId <= 0) {
            throw new IllegalArgumentException("stepId and toolId must be positive");
        }
        Objects.requireNonNull(toolCode, "toolCode must not be null");
        Objects.requireNonNull(toolName, "toolName must not be null");
        Objects.requireNonNull(sideEffectClass, "sideEffectClass must not be null");
        Objects.requireNonNull(inputSchemaHash, "inputSchemaHash must not be null");
        argumentsSnapshot = Objects.requireNonNull(argumentsSnapshot, "argumentsSnapshot must not be null").deepCopy();
        Objects.requireNonNull(argumentsHash, "argumentsHash must not be null");
        Objects.requireNonNull(policyEvaluation, "policyEvaluation must not be null");
        Objects.requireNonNull(resumeCheckpoint, "resumeCheckpoint must not be null");
    }

    @Override
    public JsonNode argumentsSnapshot() {
        return argumentsSnapshot.deepCopy();
    }
}
