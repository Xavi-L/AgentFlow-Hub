package com.agentflow.agent.dto;

import com.agentflow.agent.model.AgentApp;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;
import java.time.OffsetDateTime;

/** Full public V30 creation response; persistence-only owner/config/deletion fields stay internal. */
public record AgentAppResponse(
        String id,
        String name,
        String description,
        String systemPrompt,
        String modelProvider,
        String modelName,
        BigDecimal temperature,
        BigDecimal topP,
        Integer maxSteps,
        Integer maxToolCalls,
        Integer maxTokens,
        Integer timeoutSeconds,
        String status,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt,
        @JsonInclude(JsonInclude.Include.ALWAYS) Integer decisionMaxOutputTokens,
        @JsonInclude(JsonInclude.Include.ALWAYS) Integer finalMaxOutputTokens,
        @JsonInclude(JsonInclude.Include.ALWAYS) String decisionResponseFormat,
        @JsonInclude(JsonInclude.Include.ALWAYS) String thinkingMode,
        @JsonInclude(JsonInclude.Include.ALWAYS) Integer modelCallTimeoutSeconds,
        @JsonInclude(JsonInclude.Include.ALWAYS) String decisionProtocolMode,
        @JsonInclude(JsonInclude.Include.ALWAYS) String retrievalMode,
        @JsonInclude(JsonInclude.Include.ALWAYS) Boolean finalStreamingEnabled,
        @JsonInclude(JsonInclude.Include.ALWAYS) Boolean decisionRepairEnabled
) {
    /** Existing direct callers inherit the deployment settings. */
    public AgentAppResponse(String id, String name, String description, String systemPrompt, String modelProvider,
            String modelName, BigDecimal temperature, BigDecimal topP, Integer maxSteps, Integer maxToolCalls,
            Integer maxTokens, Integer timeoutSeconds, String status, OffsetDateTime createdAt, OffsetDateTime updatedAt) {
        this(id, name, description, systemPrompt, modelProvider, modelName, temperature, topP, maxSteps,
                maxToolCalls, maxTokens, timeoutSeconds, status, createdAt, updatedAt, null, null, null, null, null, null, null, null, null);
    }

    /** Source compatibility for V51 callers before decisionProtocolMode existed. */
    public AgentAppResponse(String id, String name, String description, String systemPrompt, String modelProvider,
            String modelName, BigDecimal temperature, BigDecimal topP, Integer maxSteps, Integer maxToolCalls,
            Integer maxTokens, Integer timeoutSeconds, String status, OffsetDateTime createdAt, OffsetDateTime updatedAt,
            Integer decisionMaxOutputTokens, Integer finalMaxOutputTokens, String decisionResponseFormat,
            String thinkingMode, Integer modelCallTimeoutSeconds) {
        this(id, name, description, systemPrompt, modelProvider, modelName, temperature, topP, maxSteps,
                maxToolCalls, maxTokens, timeoutSeconds, status, createdAt, updatedAt, decisionMaxOutputTokens,
                finalMaxOutputTokens, decisionResponseFormat, thinkingMode, modelCallTimeoutSeconds, null, null, null, null);
    }

    /** Source compatibility for V1.1/V1.2 callers before retrievalMode existed. */
    public AgentAppResponse(String id, String name, String description, String systemPrompt, String modelProvider,
            String modelName, BigDecimal temperature, BigDecimal topP, Integer maxSteps, Integer maxToolCalls,
            Integer maxTokens, Integer timeoutSeconds, String status, OffsetDateTime createdAt, OffsetDateTime updatedAt,
            Integer decisionMaxOutputTokens, Integer finalMaxOutputTokens, String decisionResponseFormat,
            String thinkingMode, Integer modelCallTimeoutSeconds, String decisionProtocolMode) {
        this(id, name, description, systemPrompt, modelProvider, modelName, temperature, topP, maxSteps,
                maxToolCalls, maxTokens, timeoutSeconds, status, createdAt, updatedAt, decisionMaxOutputTokens,
                finalMaxOutputTokens, decisionResponseFormat, thinkingMode, modelCallTimeoutSeconds,
                decisionProtocolMode, null, null, null);
    }

    /** Source compatibility for V1.3-A callers before finalStreamingEnabled existed. */
    public AgentAppResponse(String id, String name, String description, String systemPrompt, String modelProvider,
            String modelName, BigDecimal temperature, BigDecimal topP, Integer maxSteps, Integer maxToolCalls,
            Integer maxTokens, Integer timeoutSeconds, String status, OffsetDateTime createdAt, OffsetDateTime updatedAt,
            Integer decisionMaxOutputTokens, Integer finalMaxOutputTokens, String decisionResponseFormat,
            String thinkingMode, Integer modelCallTimeoutSeconds, String decisionProtocolMode, String retrievalMode) {
        this(id, name, description, systemPrompt, modelProvider, modelName, temperature, topP, maxSteps,
                maxToolCalls, maxTokens, timeoutSeconds, status, createdAt, updatedAt, decisionMaxOutputTokens,
                finalMaxOutputTokens, decisionResponseFormat, thinkingMode, modelCallTimeoutSeconds,
                decisionProtocolMode, retrievalMode, null, null);
    }

    /** Source compatibility for V1.3-B callers before decisionRepairEnabled existed. */
    public AgentAppResponse(String id, String name, String description, String systemPrompt, String modelProvider,
            String modelName, BigDecimal temperature, BigDecimal topP, Integer maxSteps, Integer maxToolCalls,
            Integer maxTokens, Integer timeoutSeconds, String status, OffsetDateTime createdAt, OffsetDateTime updatedAt,
            Integer decisionMaxOutputTokens, Integer finalMaxOutputTokens, String decisionResponseFormat,
            String thinkingMode, Integer modelCallTimeoutSeconds, String decisionProtocolMode, String retrievalMode,
            Boolean finalStreamingEnabled) {
        this(id, name, description, systemPrompt, modelProvider, modelName, temperature, topP, maxSteps,
                maxToolCalls, maxTokens, timeoutSeconds, status, createdAt, updatedAt, decisionMaxOutputTokens,
                finalMaxOutputTokens, decisionResponseFormat, thinkingMode, modelCallTimeoutSeconds,
                decisionProtocolMode, retrievalMode, finalStreamingEnabled, null);
    }

    public static AgentAppResponse from(AgentApp agentApp) {
        return new AgentAppResponse(
                String.valueOf(agentApp.getId()),
                agentApp.getName(),
                agentApp.getDescription(),
                agentApp.getSystemPrompt(),
                agentApp.getModelProvider(),
                agentApp.getModelName(),
                normalizeDecimal(agentApp.getTemperature()),
                normalizeDecimal(agentApp.getTopP()),
                agentApp.getMaxSteps(),
                agentApp.getMaxToolCalls(),
                agentApp.getMaxTokens(),
                agentApp.getTimeoutSeconds(),
                agentApp.getStatus(),
                agentApp.getCreatedAt(),
                agentApp.getUpdatedAt(),
                agentApp.getDecisionMaxOutputTokens(),
                agentApp.getFinalMaxOutputTokens(),
                agentApp.getDecisionResponseFormat(),
                agentApp.getThinkingMode(),
                agentApp.getModelCallTimeoutSeconds(),
                agentApp.getDecisionProtocolMode(),
                agentApp.getRetrievalMode(),
                agentApp.getFinalStreamingEnabled(),
                agentApp.getDecisionRepairEnabled()
        );
    }

    private static BigDecimal normalizeDecimal(BigDecimal value) {
        return value == null ? null : value.stripTrailingZeros();
    }
}
