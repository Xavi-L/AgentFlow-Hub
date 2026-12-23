package com.agentflow.agent.task.dto;

import com.agentflow.agent.approval.dto.PendingApprovalSummary;
import com.agentflow.agent.approval.repository.ApprovalRequestMapper;
import com.agentflow.agent.approval.service.ApprovalResponseMapper;
import com.agentflow.agent.task.model.AgentTask;
import com.agentflow.agent.task.model.TaskStatus;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/** Explicit projection excludes owner, idempotency fingerprint, lock version and raw snapshot. */
@Component
public class AgentTaskResponseMapper {
    private final SafeTaskPayloadProjector payloads;
    private final ApprovalRequestMapper approvalMapper;
    private final ApprovalResponseMapper approvalResponseMapper;

    public AgentTaskResponseMapper(SafeTaskPayloadProjector payloads) {
        this(payloads, null, null);
    }

    @Autowired
    public AgentTaskResponseMapper(
            SafeTaskPayloadProjector payloads,
            ApprovalRequestMapper approvalMapper,
            ApprovalResponseMapper approvalResponseMapper
    ) {
        this.payloads = payloads;
        this.approvalMapper = approvalMapper;
        this.approvalResponseMapper = approvalResponseMapper;
    }

    public AgentTaskResponse toResponse(AgentTask task) {
        PendingApprovalSummary pendingApproval = null;
        if (TaskStatus.WAITING_APPROVAL.name().equals(task.getStatus())
                && approvalMapper != null
                && approvalResponseMapper != null) {
            pendingApproval = approvalResponseMapper.toPendingSummary(
                    approvalMapper.selectPendingByTaskId(task.getId())
            );
        }
        return toResponse(task, pendingApproval);
    }

    public AgentTaskResponse toResponse(AgentTask task, PendingApprovalSummary pendingApproval) {
        return new AgentTaskResponse(
                task.getId().toString(), task.getAgentId().toString(), task.getStatus(), task.getPhase(),
                task.getTerminationReason(), task.getUserInput(), task.getMaxDecisionTurns(),
                task.getMaxToolCalls(), task.getMaxTotalTokens(), task.getReservedFinalTokens(),
                task.getDecisionTurnsUsed(), task.getToolCallsUsed(), task.getInputTokens(),
                task.getOutputTokens(), task.getTotalTokens(), task.getTokenUsageQuality(),
                task.getFinalAnswer(), payloads.parse(task.getCitations()), task.getErrorCode(),
                payloads.projectErrorMessage(task.getErrorMessage()), task.getCancelRequestedAt(),
                task.getStartedAt(), task.getCompletedAt(), task.getLastEventSequence(),
                task.getCreatedAt(), task.getUpdatedAt(), payloads.projectRecovery(task.getRecoveryMetadata()),
                TaskConfigurationResponse.from(task), TaskConversationResponse.from(task),
                pendingApproval
        );
    }
}
