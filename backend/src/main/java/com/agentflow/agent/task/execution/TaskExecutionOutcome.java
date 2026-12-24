package com.agentflow.agent.task.execution;

import com.agentflow.agent.approval.model.ApprovalSuspension;
import com.agentflow.agent.task.model.TaskTerminationReason;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.util.Objects;

/** Engine execution facts; only TaskRunner may settle the persistent task outcome. */
public record TaskExecutionOutcome(
        TaskExecutionResultType resultType,
        TaskTerminationReason terminationReason,
        String finalAnswer,
        int decisionTurnsUsed,
        int toolCallsUsed,
        TaskTokenUsage tokenUsage,
        JsonNode citations,
        String errorCode,
        String errorMessage,
        ApprovalSuspension approvalSuspension,
        boolean answerStreamed
) {
    public TaskExecutionOutcome(
            TaskExecutionResultType resultType,
            TaskTerminationReason terminationReason,
            String finalAnswer,
            int decisionTurnsUsed,
            int toolCallsUsed,
            TaskTokenUsage tokenUsage,
            JsonNode citations,
            String errorCode,
            String errorMessage
    ) {
        this(resultType, terminationReason, finalAnswer, decisionTurnsUsed, toolCallsUsed,
                tokenUsage, citations, errorCode, errorMessage, null, false);
    }

    public TaskExecutionOutcome(
            TaskExecutionResultType resultType,
            TaskTerminationReason terminationReason,
            String finalAnswer,
            int decisionTurnsUsed,
            int toolCallsUsed,
            TaskTokenUsage tokenUsage,
            JsonNode citations,
            String errorCode,
            String errorMessage,
            ApprovalSuspension approvalSuspension
    ) {
        this(resultType, terminationReason, finalAnswer, decisionTurnsUsed, toolCallsUsed,
                tokenUsage, citations, errorCode, errorMessage, approvalSuspension, false);
    }

    public TaskExecutionOutcome {
        Objects.requireNonNull(resultType, "resultType must not be null");
        if (resultType != TaskExecutionResultType.WAITING_APPROVAL) {
            Objects.requireNonNull(terminationReason, "terminationReason must not be null");
        }
        Objects.requireNonNull(tokenUsage, "tokenUsage must not be null");
        if (decisionTurnsUsed < 0 || toolCallsUsed < 0) {
            throw new IllegalArgumentException("used counters must not be negative");
        }
        citations = citations == null ? JsonNodeFactory.instance.arrayNode() : citations.deepCopy();
        if (!citations.isArray()) {
            throw new IllegalArgumentException("citations must be an array");
        }
        validateResultShape(
                resultType,
                terminationReason,
                finalAnswer,
                citations,
                errorCode,
                errorMessage,
                approvalSuspension
        );
    }

    public static TaskExecutionOutcome completed(String finalAnswer) {
        return completed(
                finalAnswer,
                TaskTerminationReason.ANSWERED,
                0,
                0,
                TaskTokenUsage.UNKNOWN_ZERO,
                JsonNodeFactory.instance.arrayNode()
        );
    }

    public static TaskExecutionOutcome completed(
            String finalAnswer,
            TaskTerminationReason terminationReason,
            int decisionTurnsUsed,
            int toolCallsUsed,
            TaskTokenUsage tokenUsage,
            JsonNode citations
    ) {
        return new TaskExecutionOutcome(
                TaskExecutionResultType.COMPLETED,
                terminationReason,
                finalAnswer,
                decisionTurnsUsed,
                toolCallsUsed,
                tokenUsage,
                citations,
                null,
                null,
                null,
                false
        );
    }

    /** Completed outcome whose ANSWER_CHUNK events were already persisted incrementally during streaming. */
    public static TaskExecutionOutcome completedStreamed(
            String finalAnswer,
            TaskTerminationReason terminationReason,
            int decisionTurnsUsed,
            int toolCallsUsed,
            TaskTokenUsage tokenUsage,
            JsonNode citations
    ) {
        return new TaskExecutionOutcome(
                TaskExecutionResultType.COMPLETED,
                terminationReason,
                finalAnswer,
                decisionTurnsUsed,
                toolCallsUsed,
                tokenUsage,
                citations,
                null,
                null,
                null,
                true
        );
    }

    public static TaskExecutionOutcome failed(String errorCode, String errorMessage) {
        return failed(
                TaskTerminationReason.SYSTEM_ERROR,
                errorCode,
                errorMessage,
                0,
                0,
                TaskTokenUsage.UNKNOWN_ZERO
        );
    }

    public static TaskExecutionOutcome failed(
            TaskTerminationReason terminationReason,
            String errorCode,
            String errorMessage,
            int decisionTurnsUsed,
            int toolCallsUsed,
            TaskTokenUsage tokenUsage
    ) {
        return new TaskExecutionOutcome(
                TaskExecutionResultType.FAILED,
                terminationReason,
                null,
                decisionTurnsUsed,
                toolCallsUsed,
                tokenUsage,
                JsonNodeFactory.instance.arrayNode(),
                errorCode,
                errorMessage
        );
    }

    public static TaskExecutionOutcome timedOut() {
        return timedOut(0, 0, TaskTokenUsage.UNKNOWN_ZERO);
    }

    public static TaskExecutionOutcome timedOut(
            int decisionTurnsUsed,
            int toolCallsUsed,
            TaskTokenUsage tokenUsage
    ) {
        return new TaskExecutionOutcome(
                TaskExecutionResultType.TIMED_OUT,
                TaskTerminationReason.DEADLINE_EXCEEDED,
                null,
                decisionTurnsUsed,
                toolCallsUsed,
                tokenUsage,
                JsonNodeFactory.instance.arrayNode(),
                null,
                null
        );
    }

    public static TaskExecutionOutcome cancelled() {
        return cancelled(0, 0, TaskTokenUsage.UNKNOWN_ZERO);
    }

    public static TaskExecutionOutcome cancelled(
            int decisionTurnsUsed,
            int toolCallsUsed,
            TaskTokenUsage tokenUsage
    ) {
        return new TaskExecutionOutcome(
                TaskExecutionResultType.CANCELLED,
                TaskTerminationReason.USER_CANCELLED,
                null,
                decisionTurnsUsed,
                toolCallsUsed,
                tokenUsage,
                JsonNodeFactory.instance.arrayNode(),
                null,
                null
        );
    }

    public static TaskExecutionOutcome waitingApproval(
            ApprovalSuspension suspension,
            int decisionTurnsUsed,
            int toolCallsUsed,
            TaskTokenUsage tokenUsage
    ) {
        return new TaskExecutionOutcome(
                TaskExecutionResultType.WAITING_APPROVAL,
                null,
                null,
                decisionTurnsUsed,
                toolCallsUsed,
                tokenUsage,
                JsonNodeFactory.instance.arrayNode(),
                null,
                null,
                Objects.requireNonNull(suspension, "suspension must not be null")
        );
    }

    @Override
    public JsonNode citations() {
        return citations.deepCopy();
    }

    private static void validateResultShape(
            TaskExecutionResultType resultType,
            TaskTerminationReason terminationReason,
            String finalAnswer,
            JsonNode citations,
            String errorCode,
            String errorMessage,
            ApprovalSuspension approvalSuspension
    ) {
        if (resultType != TaskExecutionResultType.WAITING_APPROVAL && approvalSuspension != null) {
            throw new IllegalArgumentException("non-suspended outcome must not contain approvalSuspension");
        }
        switch (resultType) {
            case COMPLETED -> {
                if (terminationReason != TaskTerminationReason.ANSWERED
                        && terminationReason != TaskTerminationReason.MAX_DECISION_TURNS
                        && terminationReason != TaskTerminationReason.MAX_TOOL_CALLS) {
                    throw new IllegalArgumentException("completed termination reason is invalid");
                }
                requireText(finalAnswer, 0, "finalAnswer");
                if (errorCode != null || errorMessage != null) {
                    throw new IllegalArgumentException("completed outcome must not contain an error");
                }
            }
            case FAILED -> {
                if (terminationReason != TaskTerminationReason.TOKEN_BUDGET_EXHAUSTED
                        && terminationReason != TaskTerminationReason.SYSTEM_ERROR) {
                    throw new IllegalArgumentException("failed termination reason is invalid");
                }
                if (finalAnswer != null || !citations.isEmpty()) {
                    throw new IllegalArgumentException("failed outcome must not contain a result");
                }
                requireText(errorCode, 64, "errorCode");
                requireText(errorMessage, 500, "errorMessage");
            }
            case TIMED_OUT -> requireEmptyResult(
                    terminationReason,
                    TaskTerminationReason.DEADLINE_EXCEEDED,
                    finalAnswer,
                    citations,
                    errorCode,
                    errorMessage
            );
            case CANCELLED -> requireEmptyResult(
                    terminationReason,
                    TaskTerminationReason.USER_CANCELLED,
                    finalAnswer,
                    citations,
                    errorCode,
                    errorMessage
            );
            case WAITING_APPROVAL -> {
                if (terminationReason != null || finalAnswer != null || !citations.isEmpty()
                        || errorCode != null || errorMessage != null || approvalSuspension == null) {
                    throw new IllegalArgumentException("waitingApproval outcome shape is invalid");
                }
            }
        }
    }

    private static void requireEmptyResult(
            TaskTerminationReason actualReason,
            TaskTerminationReason expectedReason,
            String finalAnswer,
            JsonNode citations,
            String errorCode,
            String errorMessage
    ) {
        if (actualReason != expectedReason
                || finalAnswer != null
                || !citations.isEmpty()
                || errorCode != null
                || errorMessage != null) {
            throw new IllegalArgumentException("terminal outcome shape is invalid");
        }
    }

    private static void requireText(String value, int maxLength, String field) {
        if (value == null || value.isBlank() || (maxLength > 0 && value.length() > maxLength)) {
            throw new IllegalArgumentException(field + " is invalid");
        }
    }
}
