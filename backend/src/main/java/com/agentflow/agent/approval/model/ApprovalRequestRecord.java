package com.agentflow.agent.approval.model;

import java.time.OffsetDateTime;

/** Persistence entity for {@code approval_request}. */
public class ApprovalRequestRecord {
    private Long id;
    private Long taskId;
    private Long stepId;
    private Long userId;
    private Long toolId;
    private String toolCode;
    private String toolName;
    private String sideEffectClass;
    private String inputSchemaHash;
    private String argumentsSnapshotJson;
    private String argumentsHash;
    private Long policyCheckLogId;
    private String status;
    private Long decisionBy;
    private String decisionComment;
    private OffsetDateTime decidedAt;
    private OffsetDateTime expiresAt;
    private String resumeCheckpointJson;
    private OffsetDateTime resumeConsumedAt;
    private OffsetDateTime createdAt;
    private OffsetDateTime updatedAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getTaskId() { return taskId; }
    public void setTaskId(Long taskId) { this.taskId = taskId; }
    public Long getStepId() { return stepId; }
    public void setStepId(Long stepId) { this.stepId = stepId; }
    public Long getUserId() { return userId; }
    public void setUserId(Long userId) { this.userId = userId; }
    public Long getToolId() { return toolId; }
    public void setToolId(Long toolId) { this.toolId = toolId; }
    public String getToolCode() { return toolCode; }
    public void setToolCode(String toolCode) { this.toolCode = toolCode; }
    public String getToolName() { return toolName; }
    public void setToolName(String toolName) { this.toolName = toolName; }
    public String getSideEffectClass() { return sideEffectClass; }
    public void setSideEffectClass(String sideEffectClass) { this.sideEffectClass = sideEffectClass; }
    public String getInputSchemaHash() { return inputSchemaHash; }
    public void setInputSchemaHash(String inputSchemaHash) { this.inputSchemaHash = inputSchemaHash; }
    public String getArgumentsSnapshotJson() { return argumentsSnapshotJson; }
    public void setArgumentsSnapshotJson(String argumentsSnapshotJson) { this.argumentsSnapshotJson = argumentsSnapshotJson; }
    public String getArgumentsHash() { return argumentsHash; }
    public void setArgumentsHash(String argumentsHash) { this.argumentsHash = argumentsHash; }
    public Long getPolicyCheckLogId() { return policyCheckLogId; }
    public void setPolicyCheckLogId(Long policyCheckLogId) { this.policyCheckLogId = policyCheckLogId; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public Long getDecisionBy() { return decisionBy; }
    public void setDecisionBy(Long decisionBy) { this.decisionBy = decisionBy; }
    public String getDecisionComment() { return decisionComment; }
    public void setDecisionComment(String decisionComment) { this.decisionComment = decisionComment; }
    public OffsetDateTime getDecidedAt() { return decidedAt; }
    public void setDecidedAt(OffsetDateTime decidedAt) { this.decidedAt = decidedAt; }
    public OffsetDateTime getExpiresAt() { return expiresAt; }
    public void setExpiresAt(OffsetDateTime expiresAt) { this.expiresAt = expiresAt; }
    public String getResumeCheckpointJson() { return resumeCheckpointJson; }
    public void setResumeCheckpointJson(String resumeCheckpointJson) { this.resumeCheckpointJson = resumeCheckpointJson; }
    public OffsetDateTime getResumeConsumedAt() { return resumeConsumedAt; }
    public void setResumeConsumedAt(OffsetDateTime resumeConsumedAt) { this.resumeConsumedAt = resumeConsumedAt; }
    public OffsetDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(OffsetDateTime createdAt) { this.createdAt = createdAt; }
    public OffsetDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(OffsetDateTime updatedAt) { this.updatedAt = updatedAt; }
}
