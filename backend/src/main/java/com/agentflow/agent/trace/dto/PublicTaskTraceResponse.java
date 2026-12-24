package com.agentflow.agent.trace.dto;

import com.agentflow.agent.task.dto.AgentTaskResponse;
import com.agentflow.agent.task.dto.TaskConfigurationResponse;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.agentflow.agent.task.dto.SafeTaskEventResponse;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;

/** Public, immutable Trace aggregate. All fields come from one database read snapshot. */
public record PublicTaskTraceResponse(
        AgentTaskResponse task, JsonNode executionSnapshot, List<Step> steps,
        List<SafeTaskEventResponse> events,
        List<PolicyCheck> policyChecks,
        List<Approval> approvals
) {
    public PublicTaskTraceResponse(
            AgentTaskResponse task, JsonNode executionSnapshot, List<Step> steps,
            List<SafeTaskEventResponse> events
    ) {
        this(task, executionSnapshot, steps, events, List.of(), List.of());
    }

    public PublicTaskTraceResponse(
            AgentTaskResponse task, JsonNode executionSnapshot, List<Step> steps,
            List<SafeTaskEventResponse> events, List<PolicyCheck> policyChecks
    ) {
        this(task, executionSnapshot, steps, events, policyChecks, List.of());
    }

    @JsonProperty("configuration")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public TaskConfigurationResponse configuration() { return task.configuration(); }

    public PublicTaskTraceResponse {
        Objects.requireNonNull(task, "task must not be null");
        executionSnapshot = copyJson(executionSnapshot, "executionSnapshot");
        steps = copy(steps, "steps");
        events = copy(events, "events");
        policyChecks = copy(policyChecks, "policyChecks");
        approvals = copy(approvals, "approvals");
    }

    @Override
    public JsonNode executionSnapshot() {
        return executionSnapshot.deepCopy();
    }

    public record Step(
            String id,
            int stepIndex,
            String stepType,
            String status,
            String title,
            JsonNode summary,
            String errorCode,
            String errorMessage,
            OffsetDateTime startedAt,
            OffsetDateTime endedAt,
            Long latencyMs,
            OffsetDateTime createdAt,
            List<LlmCall> llmCalls,
            List<RagRetrieval> ragRetrievals,
            List<ToolCall> toolCalls
    ) {
        public Step {
            summary = copyJson(summary, "summary");
            llmCalls = copy(llmCalls, "llmCalls");
            ragRetrievals = copy(ragRetrievals, "ragRetrievals");
            toolCalls = copy(toolCalls, "toolCalls");
        }

        @Override
        public JsonNode summary() {
            return summary.deepCopy();
        }
    }

    public record LlmCall(
            String id,
            String callType,
            String provider,
            String requestedModel,
            String resolvedModel,
            JsonNode requestSnapshot,
            String responseText,
            String finishReason,
            String providerRequestId,
            Integer inputTokens,
            Integer outputTokens,
            Integer totalTokens,
            String usageQuality,
            long latencyMs,
            String status,
            String errorCode,
            String errorMessage,
            OffsetDateTime createdAt,
            @JsonInclude(JsonInclude.Include.NON_NULL) Long firstTokenLatencyMs,
            @JsonInclude(JsonInclude.Include.NON_NULL) Boolean streamingApplied
    ) {
        public LlmCall(
                String id,
                String callType,
                String provider,
                String requestedModel,
                String resolvedModel,
                JsonNode requestSnapshot,
                String responseText,
                String finishReason,
                String providerRequestId,
                Integer inputTokens,
                Integer outputTokens,
                Integer totalTokens,
                String usageQuality,
                long latencyMs,
                String status,
                String errorCode,
                String errorMessage,
                OffsetDateTime createdAt
        ) {
            this(id, callType, provider, requestedModel, resolvedModel, requestSnapshot, responseText,
                    finishReason, providerRequestId, inputTokens, outputTokens, totalTokens, usageQuality,
                    latencyMs, status, errorCode, errorMessage, createdAt, null, null);
        }

        public LlmCall {
            requestSnapshot = copyJson(requestSnapshot, "requestSnapshot");
        }

        @Override
        public JsonNode requestSnapshot() {
            return requestSnapshot.deepCopy();
        }
    }

    public record RagRetrieval(
            String id,
            String query,
            String embeddingProfileCode,
            JsonNode corpusSnapshot,
            int topK,
            BigDecimal similarityThreshold,
            int candidateCount,
            int validHitCount,
            int staleHitCount,
            long latencyMs,
            String status,
            String errorCode,
            String errorMessage,
            OffsetDateTime createdAt,
            List<RagHit> hits,
            @JsonInclude(JsonInclude.Include.NON_NULL) String retrievalMode,
            @JsonInclude(JsonInclude.Include.NON_NULL) Integer vectorCandidateCount,
            @JsonInclude(JsonInclude.Include.NON_NULL) Integer lexicalCandidateCount,
            @JsonInclude(JsonInclude.Include.NON_NULL) Boolean rerankApplied,
            @JsonInclude(JsonInclude.Include.NON_NULL) String rerankModel,
            @JsonInclude(JsonInclude.Include.NON_NULL) Long vectorLatencyMs,
            @JsonInclude(JsonInclude.Include.NON_NULL) Long lexicalLatencyMs,
            @JsonInclude(JsonInclude.Include.NON_NULL) Long rerankLatencyMs
    ) {
        public RagRetrieval(
                String id,
                String query,
                String embeddingProfileCode,
                JsonNode corpusSnapshot,
                int topK,
                BigDecimal similarityThreshold,
                int candidateCount,
                int validHitCount,
                int staleHitCount,
                long latencyMs,
                String status,
                String errorCode,
                String errorMessage,
                OffsetDateTime createdAt,
                List<RagHit> hits
        ) {
            this(id, query, embeddingProfileCode, corpusSnapshot, topK, similarityThreshold,
                    candidateCount, validHitCount, staleHitCount, latencyMs, status, errorCode,
                    errorMessage, createdAt, hits, null, null, null, null, null, null, null, null);
        }

        public RagRetrieval {
            corpusSnapshot = copyJson(corpusSnapshot, "corpusSnapshot");
            hits = copy(hits, "hits");
        }

        @Override
        public JsonNode corpusSnapshot() {
            return corpusSnapshot.deepCopy();
        }
    }

    public record RagHit(
            String id,
            int rankNo,
            String citationId,
            String chunkIdSnapshot,
            String documentIdSnapshot,
            String knowledgeBaseIdSnapshot,
            long vectorGeneration,
            BigDecimal score,
            String contentSnapshot,
            JsonNode metadataSnapshot,
            OffsetDateTime createdAt
    ) {
        public RagHit {
            metadataSnapshot = copyJson(metadataSnapshot, "metadataSnapshot");
        }

        @Override
        public JsonNode metadataSnapshot() {
            return metadataSnapshot.deepCopy();
        }
    }

    public record ToolCall(
            String id,
            String toolId,
            String toolCode,
            String toolName,
            JsonNode arguments,
            JsonNode result,
            String status,
            int retryCount,
            Integer latencyMs,
            String errorCode,
            String errorMessage,
            OffsetDateTime startedAt,
            OffsetDateTime finishedAt,
            OffsetDateTime createdAt,
            String toolType,
            String mcpServerCode
    ) {
        public ToolCall(
                String id,
                String toolId,
                String toolCode,
                String toolName,
                JsonNode arguments,
                JsonNode result,
                String status,
                int retryCount,
                Integer latencyMs,
                String errorCode,
                String errorMessage,
                OffsetDateTime startedAt,
                OffsetDateTime finishedAt,
                OffsetDateTime createdAt
        ) {
            this(id, toolId, toolCode, toolName, arguments, result, status, retryCount,
                    latencyMs, errorCode, errorMessage, startedAt, finishedAt, createdAt,
                    "BUILTIN", null);
        }

        public ToolCall {
            arguments = copyJson(arguments, "arguments");
            result = result == null ? null : result.deepCopy();
        }

        @Override
        public JsonNode arguments() {
            return arguments.deepCopy();
        }

        @Override
        public JsonNode result() {
            return result == null ? null : result.deepCopy();
        }
    }

    public record PolicyCheck(
            String id,
            String stepId,
            String toolId,
            String toolCode,
            String policyVersion,
            String decision,
            List<String> policyCodes,
            String safeReason,
            String inputFingerprint,
            OffsetDateTime createdAt
    ) {
        public PolicyCheck {
            policyCodes = copy(policyCodes, "policyCodes");
        }
    }

    public record Approval(
            String id,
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
        public Approval {
            argumentsSnapshot = copyJson(argumentsSnapshot, "argumentsSnapshot");
        }

        @Override
        public JsonNode argumentsSnapshot() {
            return argumentsSnapshot.deepCopy();
        }
    }

    private static JsonNode copyJson(JsonNode value, String field) {
        return Objects.requireNonNull(value, field + " must not be null").deepCopy();
    }

    private static <T> List<T> copy(List<T> values, String field) {
        List<T> result = List.copyOf(Objects.requireNonNull(values, field + " must not be null"));
        if (result.stream().anyMatch(Objects::isNull)) {
            throw new IllegalArgumentException(field + " must not contain null entries");
        }
        return result;
    }
}
