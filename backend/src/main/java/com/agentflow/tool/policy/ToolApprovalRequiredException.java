package com.agentflow.tool.policy;

import com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot.ToolSnapshot;
import com.agentflow.tool.ToolDefinition;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Objects;

/**
 * Internal control signal raised by ToolRuntime after hard validation succeeds and ToolPolicy
 * decides {@link ToolPolicyDecision#REQUIRE_APPROVAL} for an unapproved invocation.
 */
public class ToolApprovalRequiredException extends RuntimeException {
    private final ToolDefinition tool;
    private final ToolSnapshot frozenTool;
    private final ToolPolicyEvaluation evaluation;
    private final JsonNode arguments;

    public ToolApprovalRequiredException(
            ToolDefinition tool,
            ToolSnapshot frozenTool,
            ToolPolicyEvaluation evaluation,
            JsonNode arguments
    ) {
        super(evaluation.safeReason());
        this.tool = Objects.requireNonNull(tool, "tool must not be null");
        this.frozenTool = Objects.requireNonNull(frozenTool, "frozenTool must not be null");
        this.evaluation = Objects.requireNonNull(evaluation, "evaluation must not be null");
        this.arguments = Objects.requireNonNull(arguments, "arguments must not be null").deepCopy();
    }

    public ToolDefinition tool() {
        return tool;
    }

    public ToolSnapshot frozenTool() {
        return frozenTool;
    }

    public ToolPolicyEvaluation evaluation() {
        return evaluation;
    }

    public JsonNode arguments() {
        return arguments.deepCopy();
    }
}
