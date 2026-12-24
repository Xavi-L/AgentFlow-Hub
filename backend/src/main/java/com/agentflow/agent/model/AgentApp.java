package com.agentflow.agent.model;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import java.math.BigDecimal;
import java.time.OffsetDateTime;

/**
 * 中文：{@code agent_app} 的持久化模型。它只表示 Agent 配置元数据，不表示工具、知识库、
 * Prompt 版本或一次可执行任务。
 *
 * <p>English: Persistence model for {@code agent_app}. It represents Agent configuration
 * metadata only, not tool/knowledge bindings, prompt versions, or an executable task.
 */
@TableName("agent_app")
public class AgentApp {

    @TableId(value = "id", type = IdType.ASSIGN_ID)
    private Long id;

    @TableField("user_id")
    private Long userId;

    private String name;
    private String description;

    @TableField("system_prompt")
    private String systemPrompt;

    @TableField("model_provider")
    private String modelProvider;

    @TableField("model_name")
    private String modelName;

    private BigDecimal temperature;

    @TableField("top_p")
    private BigDecimal topP;

    @TableField("max_steps")
    private Integer maxSteps;

    @TableField("max_tool_calls")
    private Integer maxToolCalls;

    @TableField("max_tokens")
    private Integer maxTokens;

    @TableField("timeout_seconds")
    private Integer timeoutSeconds;

    @TableField("decision_max_output_tokens")
    private Integer decisionMaxOutputTokens;

    @TableField("final_max_output_tokens")
    private Integer finalMaxOutputTokens;

    @TableField("decision_response_format")
    private String decisionResponseFormat;

    @TableField("thinking_mode")
    private String thinkingMode;

    @TableField("model_call_timeout_seconds")
    private Integer modelCallTimeoutSeconds;

    @TableField("decision_protocol_mode")
    private String decisionProtocolMode;

    @TableField("retrieval_mode")
    private String retrievalMode;

    @TableField("final_streaming_enabled")
    private Boolean finalStreamingEnabled;

    @TableField("decision_repair_enabled")
    private Boolean decisionRepairEnabled;

    private String status;

    /** Internal extension data. V30 never accepts or returns this field. */
    private String config;

    @TableField("created_at")
    private OffsetDateTime createdAt;

    @TableField("updated_at")
    private OffsetDateTime updatedAt;

    @TableField("deleted_at")
    private OffsetDateTime deletedAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getUserId() {
        return userId;
    }

    public void setUserId(Long userId) {
        this.userId = userId;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public String getSystemPrompt() {
        return systemPrompt;
    }

    public void setSystemPrompt(String systemPrompt) {
        this.systemPrompt = systemPrompt;
    }

    public String getModelProvider() {
        return modelProvider;
    }

    public void setModelProvider(String modelProvider) {
        this.modelProvider = modelProvider;
    }

    public String getModelName() {
        return modelName;
    }

    public void setModelName(String modelName) {
        this.modelName = modelName;
    }

    public BigDecimal getTemperature() {
        return temperature;
    }

    public void setTemperature(BigDecimal temperature) {
        this.temperature = temperature;
    }

    public BigDecimal getTopP() {
        return topP;
    }

    public void setTopP(BigDecimal topP) {
        this.topP = topP;
    }

    public Integer getMaxSteps() {
        return maxSteps;
    }

    public void setMaxSteps(Integer maxSteps) {
        this.maxSteps = maxSteps;
    }

    public Integer getMaxToolCalls() {
        return maxToolCalls;
    }

    public void setMaxToolCalls(Integer maxToolCalls) {
        this.maxToolCalls = maxToolCalls;
    }

    public Integer getMaxTokens() {
        return maxTokens;
    }

    public void setMaxTokens(Integer maxTokens) {
        this.maxTokens = maxTokens;
    }

    public Integer getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public void setTimeoutSeconds(Integer timeoutSeconds) {
        this.timeoutSeconds = timeoutSeconds;
    }

    public Integer getDecisionMaxOutputTokens() { return decisionMaxOutputTokens; }

    public void setDecisionMaxOutputTokens(Integer value) { decisionMaxOutputTokens = value; }

    public Integer getFinalMaxOutputTokens() { return finalMaxOutputTokens; }

    public void setFinalMaxOutputTokens(Integer value) { finalMaxOutputTokens = value; }

    public String getDecisionResponseFormat() { return decisionResponseFormat; }

    public void setDecisionResponseFormat(String value) { decisionResponseFormat = value; }

    public String getThinkingMode() { return thinkingMode; }

    public void setThinkingMode(String value) { thinkingMode = value; }

    public Integer getModelCallTimeoutSeconds() { return modelCallTimeoutSeconds; }

    public void setModelCallTimeoutSeconds(Integer value) { modelCallTimeoutSeconds = value; }

    public String getDecisionProtocolMode() { return decisionProtocolMode; }

    public void setDecisionProtocolMode(String value) { decisionProtocolMode = value; }

    public String getRetrievalMode() { return retrievalMode; }

    public void setRetrievalMode(String value) { retrievalMode = value; }

    public Boolean getFinalStreamingEnabled() { return finalStreamingEnabled; }

    public void setFinalStreamingEnabled(Boolean value) { finalStreamingEnabled = value; }

    public Boolean getDecisionRepairEnabled() { return decisionRepairEnabled; }

    public void setDecisionRepairEnabled(Boolean value) { decisionRepairEnabled = value; }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public String getConfig() {
        return config;
    }

    public void setConfig(String config) {
        this.config = config;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(OffsetDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public OffsetDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(OffsetDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }

    public OffsetDateTime getDeletedAt() {
        return deletedAt;
    }

    public void setDeletedAt(OffsetDateTime deletedAt) {
        this.deletedAt = deletedAt;
    }
}
