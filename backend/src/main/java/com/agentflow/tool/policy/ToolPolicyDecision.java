package com.agentflow.tool.policy;

/** Deterministic outcomes produced by {@link ToolPolicyEvaluator} after ToolRuntime hard checks. */
public enum ToolPolicyDecision {
    ALLOW,
    ALLOW_WITH_WARNING,
    BLOCK,
    REQUIRE_APPROVAL
}
