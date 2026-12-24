package com.agentflow.agent.settings;

import com.agentflow.agent.rag.RetrievalMode;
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
        @JsonInclude(JsonInclude.Include.NON_NULL) String decisionProtocolMode,
        @JsonInclude(JsonInclude.Include.NON_NULL) String retrievalMode,
        @JsonInclude(JsonInclude.Include.NON_NULL) Boolean finalStreamingEnabled,
        @JsonInclude(JsonInclude.Include.NON_NULL) Boolean decisionRepairEnabled
) {
    /** Historical v2 snapshots before V1.1-A had no V1.1+ fields. */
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
                decisionResponseFormat, thinkingMode, modelCallTimeoutSeconds, sources,
                null, null, null, null);
    }

    /** Backward-compatible V1.1/V1.2 constructor. */
    public ResolvedAgentExecutionSettings(
            String policyVersion,
            int decisionMaxOutputTokens,
            int finalMaxOutputTokens,
            String decisionResponseFormat,
            String thinkingMode,
            int modelCallTimeoutSeconds,
            Map<String, String> sources,
            String decisionProtocolMode
    ) {
        this(policyVersion, decisionMaxOutputTokens, finalMaxOutputTokens,
                decisionResponseFormat, thinkingMode, modelCallTimeoutSeconds, sources,
                decisionProtocolMode, null, null, null);
    }

    /** Backward-compatible V1.3-A constructor. */
    public ResolvedAgentExecutionSettings(
            String policyVersion,
            int decisionMaxOutputTokens,
            int finalMaxOutputTokens,
            String decisionResponseFormat,
            String thinkingMode,
            int modelCallTimeoutSeconds,
            Map<String, String> sources,
            String decisionProtocolMode,
            String retrievalMode
    ) {
        this(policyVersion, decisionMaxOutputTokens, finalMaxOutputTokens,
                decisionResponseFormat, thinkingMode, modelCallTimeoutSeconds, sources,
                decisionProtocolMode, retrievalMode, null, null);
    }

    /** Backward-compatible V1.3-B constructor. */
    public ResolvedAgentExecutionSettings(
            String policyVersion,
            int decisionMaxOutputTokens,
            int finalMaxOutputTokens,
            String decisionResponseFormat,
            String thinkingMode,
            int modelCallTimeoutSeconds,
            Map<String, String> sources,
            String decisionProtocolMode,
            String retrievalMode,
            Boolean finalStreamingEnabled
    ) {
        this(policyVersion, decisionMaxOutputTokens, finalMaxOutputTokens,
                decisionResponseFormat, thinkingMode, modelCallTimeoutSeconds, sources,
                decisionProtocolMode, retrievalMode, finalStreamingEnabled, null);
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

    public String effectiveRetrievalMode() {
        return retrievalMode == null || retrievalMode.isBlank()
                ? RetrievalMode.VECTOR_ONLY.name()
                : retrievalMode;
    }

    public boolean effectiveFinalStreamingEnabled() {
        return Boolean.TRUE.equals(finalStreamingEnabled);
    }

    public boolean effectiveDecisionRepairEnabled() {
        return Boolean.TRUE.equals(decisionRepairEnabled);
    }
}
