package com.agentflow.tool.policy;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import java.util.Objects;

/** Raised when ToolPolicy deterministically blocks a hard-validated tool invocation. */
public final class ToolPolicyBlockedException extends BusinessException {
    private final ToolPolicyEvaluation evaluation;

    public ToolPolicyBlockedException(ToolPolicyEvaluation evaluation) {
        super(ErrorCode.TOOL_POLICY_BLOCKED, Objects.requireNonNull(evaluation, "evaluation must not be null").safeReason());
        this.evaluation = evaluation;
    }

    public ToolPolicyEvaluation evaluation() {
        return evaluation;
    }
}
