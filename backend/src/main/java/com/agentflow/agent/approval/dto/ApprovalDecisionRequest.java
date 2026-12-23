package com.agentflow.agent.approval.dto;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;

/** Optional request body for POST /api/v1/approvals/{approvalId}/approve or /reject. */
@JsonDeserialize(using = ApprovalDecisionRequestDeserializer.class)
public record ApprovalDecisionRequest(String comment) {
    public static final ApprovalDecisionRequest EMPTY = new ApprovalDecisionRequest(null);
}
