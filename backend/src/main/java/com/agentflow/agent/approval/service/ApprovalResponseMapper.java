package com.agentflow.agent.approval.service;

import com.agentflow.agent.approval.dto.ApprovalResponse;
import com.agentflow.agent.approval.dto.PendingApprovalSummary;
import com.agentflow.agent.approval.model.ApprovalRequestRecord;
import com.agentflow.agent.task.dto.SafeTaskPayloadProjector;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Objects;
import org.springframework.stereotype.Component;

/** Projects persisted approval records into public DTOs without exposing internal resume checkpoints. */
@Component
public class ApprovalResponseMapper {
    private final SafeTaskPayloadProjector payloadProjector;

    public ApprovalResponseMapper(SafeTaskPayloadProjector payloadProjector) {
        this.payloadProjector = Objects.requireNonNull(payloadProjector, "payloadProjector must not be null");
    }

    public ApprovalResponse toResponse(ApprovalRequestRecord record) {
        Objects.requireNonNull(record, "record must not be null");
        JsonNode safeArgs = payloadProjector.parse(record.getArgumentsSnapshotJson());
        return new ApprovalResponse(
                record.getId().toString(),
                record.getTaskId().toString(),
                record.getStepId().toString(),
                record.getToolId().toString(),
                record.getToolCode(),
                record.getToolName(),
                record.getSideEffectClass(),
                safeArgs,
                record.getArgumentsHash(),
                record.getPolicyCheckLogId().toString(),
                record.getStatus(),
                record.getDecisionBy() == null ? null : record.getDecisionBy().toString(),
                payloadProjector.projectText(record.getDecisionComment()),
                record.getDecidedAt(),
                record.getExpiresAt(),
                record.getCreatedAt(),
                record.getUpdatedAt()
        );
    }

    public PendingApprovalSummary toPendingSummary(ApprovalRequestRecord record) {
        if (record == null) {
            return null;
        }
        JsonNode safeArgs = payloadProjector.parse(record.getArgumentsSnapshotJson());
        return new PendingApprovalSummary(
                record.getId().toString(),
                record.getStepId().toString(),
                record.getToolId().toString(),
                record.getToolCode(),
                record.getToolName(),
                record.getSideEffectClass(),
                safeArgs,
                record.getStatus(),
                record.getExpiresAt(),
                record.getCreatedAt()
        );
    }
}
