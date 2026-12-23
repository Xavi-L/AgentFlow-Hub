package com.agentflow.tool;

/** Unified entry point for executing a persisted tool definition. */
public interface ToolRuntime {
    ToolExecutionResult execute(ToolExecutionCommand command);

    /** Recheck task authorization before reusing an observation; creates no actual-call log. */
    default void validateTaskSnapshot(ToolExecutionCommand command) {
        throw new UnsupportedOperationException("Task snapshot validation is not configured");
    }

    /** Persists a REJECTED tool_call_log when human approval rejects a suspended write call. */
    default void recordApprovalRejected(ToolExecutionCommand command, String safeReason) {
        throw new UnsupportedOperationException("Approval rejection audit logging is not configured");
    }
}
