package com.agentflow.agent.settings;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.Map;
import java.util.Objects;

/** Effective per-Agent settings, ready to freeze into a new task's execution snapshot. */
public record ResolvedAgentExecutionSettings(
        String policyVersion,
        int decisionMaxOutputTokens,
        int finalMaxOutputTokens,
        String decisionResponseFormat,
        String thinkingMode,
        int modelCallTimeoutSeconds,
        Map<String, String> sources,
        @JsonInclude(JsonInclude.Include.NON_NULL) String decisionProtocolMode
) {
    /** Historical v2 snapshots before V1.1-A had no decisionProtocolMode field. */
    public ResolvedAgentExecutionSettings(
            String policyVersion,
            int decisionMaxOutputTokens,
            int finalMaxOutputTokens,
            String decisionResponseFormat,
            String thinkingMode,
            int modelCallTimeoutSeconds,
            Map<String, String> sources
    ) {
        this(policyVersion, decisionMaxOutputTokens, finalMaxOutputTokens,
                decisionResponseFormat, thinkingMode, modelCallTimeoutSeconds, sources, null);
    }

    public ResolvedAgentExecutionSettings {
        Objects.requireNonNull(policyVersion, "policyVersion must not be null");
        Objects.requireNonNull(decisionResponseFormat, "decisionResponseFormat must not be null");
        Objects.requireNonNull(thinkingMode, "thinkingMode must not be null");
        sources = Map.copyOf(sources);
    }

    public String effectiveDecisionProtocolMode() {
        return decisionProtocolMode == null || decisionProtocolMode.isBlank()
                ? AgentExecutionSettingsPolicy.STRICT_JSON
                : decisionProtocolMode;
    }
}
