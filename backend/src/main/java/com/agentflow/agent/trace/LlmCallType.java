package com.agentflow.agent.trace;

/** The model calls represented in the V19/V31 Trace schema. */
public enum LlmCallType {
    DECISION(StepType.LLM_DECISION),
    DECISION_REPAIR(StepType.LLM_DECISION_REPAIR),
    FINAL_GENERATION(StepType.LLM_FINAL_GENERATION);

    private final StepType requiredStepType;

    LlmCallType(StepType requiredStepType) {
        this.requiredStepType = requiredStepType;
    }

    public StepType requiredStepType() {
        return requiredStepType;
    }
}
