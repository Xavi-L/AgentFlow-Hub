package com.agentflow.tool.policy.model;

import java.time.OffsetDateTime;

/** Durable audit row persisted for every task-scoped ToolPolicy evaluation. */
public class PolicyCheckLogRecord {
    private Long id;
    private Long taskId;
    private Long stepId;
    private Long toolId;
    private String toolCode;
    private String policyVersion;
    private String decision;
    private String policyCodesJson;
    private String safeReason;
    private String inputFingerprint;
    private OffsetDateTime createdAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getTaskId() { return taskId; }
    public void setTaskId(Long taskId) { this.taskId = taskId; }
    public Long getStepId() { return stepId; }
    public void setStepId(Long stepId) { this.stepId = stepId; }
    public Long getToolId() { return toolId; }
    public void setToolId(Long toolId) { this.toolId = toolId; }
    public String getToolCode() { return toolCode; }
    public void setToolCode(String toolCode) { this.toolCode = toolCode; }
    public String getPolicyVersion() { return policyVersion; }
    public void setPolicyVersion(String policyVersion) { this.policyVersion = policyVersion; }
    public String getDecision() { return decision; }
    public void setDecision(String decision) { this.decision = decision; }
    public String getPolicyCodesJson() { return policyCodesJson; }
    public void setPolicyCodesJson(String policyCodesJson) { this.policyCodesJson = policyCodesJson; }
    public String getSafeReason() { return safeReason; }
    public void setSafeReason(String safeReason) { this.safeReason = safeReason; }
    public String getInputFingerprint() { return inputFingerprint; }
    public void setInputFingerprint(String inputFingerprint) { this.inputFingerprint = inputFingerprint; }
    public OffsetDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(OffsetDateTime createdAt) { this.createdAt = createdAt; }
}
