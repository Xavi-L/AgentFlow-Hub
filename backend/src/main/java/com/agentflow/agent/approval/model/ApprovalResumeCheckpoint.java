package com.agentflow.agent.approval.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Minimal deterministic checkpoint persisted inside {@code approval_request.resume_checkpoint}
 * so the task can cleanly resume after human approval/rejection (even across JVM restarts)
 * without re-running RAG or earlier read-only tools.
 */
public record ApprovalResumeCheckpoint(
        String schemaVersion,
        long remainingExecutionMs,
        int decisionTurnsUsed,
        int toolCallsUsed,
        int inputTokens,
        int outputTokens,
        boolean exactUsage,
        boolean estimatedUsage,
        long pendingStepId,
        int pendingStepIndex,
        long toolId,
        String toolCode,
        String duplicateKey,
        List<JsonNode> observations,
        Map<String, Integer> duplicateCounts,
        Map<String, ObjectNode> cachedObservations,
        Set<String> rejectedActionKeys
) {
    public static final String SCHEMA_VERSION = "approval-resume-checkpoint-v1";

    public ApprovalResumeCheckpoint {
        if (schemaVersion == null || schemaVersion.isBlank()) {
            throw new IllegalArgumentException("schemaVersion must not be blank");
        }
        if (remainingExecutionMs < 1) {
            throw new IllegalArgumentException("remainingExecutionMs must be positive");
        }
        if (decisionTurnsUsed < 0 || toolCallsUsed < 0 || inputTokens < 0 || outputTokens < 0) {
            throw new IllegalArgumentException("counters must not be negative");
        }
        if (pendingStepId <= 0 || pendingStepIndex < 0 || toolId <= 0) {
            throw new IllegalArgumentException("pending step and tool references must be valid");
        }
        if (toolCode == null || toolCode.isBlank() || duplicateKey == null || duplicateKey.isBlank()) {
            throw new IllegalArgumentException("toolCode and duplicateKey must not be blank");
        }
        observations = observations == null ? List.of() : List.copyOf(observations);
        duplicateCounts = duplicateCounts == null ? Map.of() : Map.copyOf(duplicateCounts);
        cachedObservations = cachedObservations == null ? Map.of() : Map.copyOf(cachedObservations);
        rejectedActionKeys = rejectedActionKeys == null ? Set.of() : Set.copyOf(rejectedActionKeys);
    }
}
