package com.agentflow.tool;

import java.util.Objects;

/** Task-scoped identity passed to idempotent built-in write handlers. */
public record BuiltinToolExecutionContext(
        long userId,
        long taskId,
        long stepId,
        String idempotencyKey
) {
    public BuiltinToolExecutionContext {
        if (userId <= 0 || taskId <= 0 || stepId <= 0) {
            throw new IllegalArgumentException("userId, taskId, and stepId must be positive");
        }
        Objects.requireNonNull(idempotencyKey, "idempotencyKey must not be null");
        if (idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("idempotencyKey must not be blank");
        }
    }

    public static BuiltinToolExecutionContext forTaskStep(long userId, long taskId, long stepId) {
        return new BuiltinToolExecutionContext(
                userId,
                taskId,
                stepId,
                "task:" + taskId + ":step:" + stepId
        );
    }
}
