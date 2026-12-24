package com.agentflow.agent.engine;

import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

/** Deployment ceiling; each call also obeys the frozen task budget and context limit. */
@Component
@Validated
@ConfigurationProperties("agentflow.task.execution")
public class TaskExecutionProperties {
    @Min(1)
    @Max(64)
    private int maxConcurrentExternalCalls = 4;

    public int getMaxConcurrentExternalCalls() { return maxConcurrentExternalCalls; }

    public void setMaxConcurrentExternalCalls(int maxConcurrentExternalCalls) {
        this.maxConcurrentExternalCalls = maxConcurrentExternalCalls;
    }

    @Min(1)
    @Max(16384)
    private int decisionMaxOutputTokens = 512;
    private boolean decisionJsonSchemaEnabled;
    private boolean decisionJsonObjectEnabled;
    private boolean providerThinkingDisabled;
    private String decisionProtocolMode = "STRICT_JSON";
    private String retrievalMode = "VECTOR_ONLY";
    private boolean finalStreamingEnabled;
    private boolean decisionRepairEnabled;
    @Min(1)
    @Max(16384)
    private Integer finalMaxOutputTokens;
    @Min(1)
    @Max(20)
    private int maxConversationHistoryTurns = 6;
    @Min(128)
    @Max(16384)
    private int maxConversationHistoryTokens = 2048;

    @AssertTrue(message = "decision JSON schema and JSON object modes are mutually exclusive")
    public boolean isDecisionFormatExclusive() {
        return !decisionJsonSchemaEnabled || !decisionJsonObjectEnabled;
    }

    @AssertTrue(message = "decisionProtocolMode must be STRICT_JSON or NATIVE_TOOL_CALL")
    public boolean isDecisionProtocolModeValid() {
        return "STRICT_JSON".equals(decisionProtocolMode) || "NATIVE_TOOL_CALL".equals(decisionProtocolMode);
    }

    @AssertTrue(message = "retrievalMode must be VECTOR_ONLY, HYBRID_RRF, or HYBRID_RRF_RERANK")
    public boolean isRetrievalModeValid() {
        return com.agentflow.agent.rag.RetrievalMode.isValid(retrievalMode);
    }

    public String getRetrievalMode() {
        return retrievalMode;
    }

    public void setRetrievalMode(String retrievalMode) {
        this.retrievalMode = retrievalMode;
    }

    public boolean isFinalStreamingEnabled() {
        return finalStreamingEnabled;
    }

    public void setFinalStreamingEnabled(boolean finalStreamingEnabled) {
        this.finalStreamingEnabled = finalStreamingEnabled;
    }

    public boolean isDecisionRepairEnabled() {
        return decisionRepairEnabled;
    }

    public void setDecisionRepairEnabled(boolean decisionRepairEnabled) {
        this.decisionRepairEnabled = decisionRepairEnabled;
    }

    public String getDecisionProtocolMode() {
        return decisionProtocolMode;
    }

    public void setDecisionProtocolMode(String decisionProtocolMode) {
        this.decisionProtocolMode = decisionProtocolMode;
    }

    public boolean isDecisionJsonObjectEnabled() {
        return decisionJsonObjectEnabled;
    }

    public void setDecisionJsonObjectEnabled(boolean decisionJsonObjectEnabled) {
        this.decisionJsonObjectEnabled = decisionJsonObjectEnabled;
    }

    public boolean isProviderThinkingDisabled() {
        return providerThinkingDisabled;
    }

    public void setProviderThinkingDisabled(boolean providerThinkingDisabled) {
        this.providerThinkingDisabled = providerThinkingDisabled;
    }

    public Integer getFinalMaxOutputTokens() {
        return finalMaxOutputTokens;
    }

    public void setFinalMaxOutputTokens(Integer finalMaxOutputTokens) {
        this.finalMaxOutputTokens = finalMaxOutputTokens;
    }

    public boolean isDecisionJsonSchemaEnabled() {
        return decisionJsonSchemaEnabled;
    }

    public void setDecisionJsonSchemaEnabled(boolean decisionJsonSchemaEnabled) {
        this.decisionJsonSchemaEnabled = decisionJsonSchemaEnabled;
    }

    public int getDecisionMaxOutputTokens() {
        return decisionMaxOutputTokens;
    }

    public void setDecisionMaxOutputTokens(int decisionMaxOutputTokens) {
        this.decisionMaxOutputTokens = decisionMaxOutputTokens;
    }

    public int getMaxConversationHistoryTurns() {
        return maxConversationHistoryTurns;
    }

    public void setMaxConversationHistoryTurns(int maxConversationHistoryTurns) {
        this.maxConversationHistoryTurns = maxConversationHistoryTurns;
    }

    public int getMaxConversationHistoryTokens() {
        return maxConversationHistoryTokens;
    }

    public void setMaxConversationHistoryTokens(int maxConversationHistoryTokens) {
        this.maxConversationHistoryTokens = maxConversationHistoryTokens;
    }
}
