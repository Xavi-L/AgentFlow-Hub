package com.agentflow.agent.approval.service;

import com.agentflow.agent.approval.TaskApprovalProperties;
import com.agentflow.agent.approval.dto.ApprovalResponse;
import com.agentflow.agent.approval.model.ApprovalRequestRecord;
import com.agentflow.agent.approval.model.ApprovalResumeCheckpoint;
import com.agentflow.agent.approval.model.ApprovalStatus;
import com.agentflow.agent.approval.model.ApprovalSuspension;
import com.agentflow.agent.approval.model.TaskResumeContext;
import com.agentflow.agent.approval.repository.ApprovalRequestMapper;
import com.agentflow.agent.task.dto.SafeTaskPayloadProjector;
import com.agentflow.agent.task.execution.TaskExecutionOutcome;
import com.agentflow.agent.task.execution.TaskExecutionResultType;
import com.agentflow.agent.task.execution.TaskTokenUsage;
import com.agentflow.agent.task.model.AgentTask;
import com.agentflow.agent.task.model.TaskEventType;
import com.agentflow.agent.task.model.TaskStatus;
import com.agentflow.agent.task.repository.AgentTaskMapper;
import com.agentflow.agent.task.service.TaskEventAppender;
import com.agentflow.agent.trace.TracePayloadSanitizer;
import com.agentflow.agent.trace.repository.AgentStepMapper;
import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.tool.policy.PolicyCheckLogService;
import com.agentflow.user.security.AuthenticatedUser;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Owns every short transactional state transition touching {@code approval_request} and
 * {@code agent_task}. All four-way competitors (suspend, approve/reject, cancel, expire) lock
 * {@code agent_task} BEFORE {@code approval_request} so PostgreSQL deadlocks cannot occur.
 */
@Service
public class ApprovalTransactionService {
    private final AgentTaskMapper taskMapper;
    private final AgentStepMapper stepMapper;
    private final ApprovalRequestMapper approvalMapper;
    private final PolicyCheckLogService policyCheckLogService;
    private final TaskEventAppender eventAppender;
    private final TracePayloadSanitizer traceSanitizer;
    private final SafeTaskPayloadProjector payloadProjector;
    private final ApprovalResponseMapper responseMapper;
    private final TaskApprovalProperties properties;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public ApprovalTransactionService(
            AgentTaskMapper taskMapper,
            AgentStepMapper stepMapper,
            ApprovalRequestMapper approvalMapper,
            PolicyCheckLogService policyCheckLogService,
            TaskEventAppender eventAppender,
            TracePayloadSanitizer traceSanitizer,
            SafeTaskPayloadProjector payloadProjector,
            ApprovalResponseMapper responseMapper,
            TaskApprovalProperties properties,
            ObjectMapper objectMapper,
            Clock clock
    ) {
        this.taskMapper = Objects.requireNonNull(taskMapper, "taskMapper must not be null");
        this.stepMapper = Objects.requireNonNull(stepMapper, "stepMapper must not be null");
        this.approvalMapper = Objects.requireNonNull(approvalMapper, "approvalMapper must not be null");
        this.policyCheckLogService = Objects.requireNonNull(policyCheckLogService, "policyCheckLogService must not be null");
        this.eventAppender = Objects.requireNonNull(eventAppender, "eventAppender must not be null");
        this.traceSanitizer = Objects.requireNonNull(traceSanitizer, "traceSanitizer must not be null");
        this.payloadProjector = Objects.requireNonNull(payloadProjector, "payloadProjector must not be null");
        this.responseMapper = Objects.requireNonNull(responseMapper, "responseMapper must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    /**
     * Atomically commits: policy_check_log(REQUIRE_APPROVAL) + approval_request(PENDING) +
     * agent_task(RUNNING -> WAITING_APPROVAL) + APPROVAL_REQUIRED event.
     * If cancellation was already requested, settles directly as CANCELLED instead.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 5)
    public boolean suspendForApproval(long taskId, TaskExecutionOutcome observed, Instant observedAt) {
        if (observed == null || observed.resultType() != TaskExecutionResultType.WAITING_APPROVAL
                || observed.approvalSuspension() == null) {
            throw new IllegalArgumentException("Expected a WAITING_APPROVAL execution outcome");
        }
        AgentTask task = taskMapper.selectByIdForUpdate(taskId);
        if (task == null) {
            throw new IllegalStateException("Suspension task is missing");
        }
        if (TaskStatus.valueOf(task.getStatus()).isTerminal()
                || TaskStatus.WAITING_APPROVAL.name().equals(task.getStatus())) {
            return true;
        }
        if (!TaskStatus.RUNNING.name().equals(task.getStatus())) {
            throw new IllegalStateException("Approval suspension requires a RUNNING task");
        }

        ApprovalSuspension suspension = observed.approvalSuspension();
        OffsetDateTime suspendedAt = observedAt.atOffset(ZoneOffset.UTC);
        TaskTokenUsage usage = observed.tokenUsage();

        if (task.getCancelRequestedAt() != null) {
            stepMapper.failSuspendedStep(
                    taskId,
                    suspension.stepId(),
                    "USER_CANCELLED",
                    "Task cancellation was requested before approval suspension",
                    suspendedAt
            );
            int affected = taskMapper.finishRunningCancellation(
                    taskId,
                    observed.decisionTurnsUsed(),
                    observed.toolCallsUsed(),
                    usage.inputTokens(),
                    usage.outputTokens(),
                    usage.totalTokens(),
                    usage.quality().name(),
                    suspendedAt,
                    now()
            );
            if (affected != 1) {
                throw new IllegalStateException("Locked cancellation transition was rejected");
            }
            ObjectNode cancelPayload = objectMapper.createObjectNode()
                    .put("status", TaskStatus.CANCELLED.name())
                    .put("terminationReason", "USER_CANCELLED");
            eventAppender.append(taskId, TaskEventType.TASK_CANCELLED, cancelPayload);
            return true;
        }

        Long policyLogId = policyCheckLogService.recordInCurrentTransaction(
                taskId,
                suspension.stepId(),
                suspension.toolId(),
                suspension.toolCode(),
                suspension.policyEvaluation(),
                suspendedAt
        );

        String safeArgsJson = traceSanitizer.sanitizeToolJson(
                suspension.argumentsSnapshot(),
                "approval arguments snapshot"
        );
        String checkpointJson = toJson(suspension.resumeCheckpoint());
        OffsetDateTime expiresAt = suspendedAt.plusSeconds(properties.getDefaultTtlSeconds());

        ApprovalRequestRecord approval = new ApprovalRequestRecord();
        approval.setId(IdWorker.getId());
        approval.setTaskId(taskId);
        approval.setStepId(suspension.stepId());
        approval.setUserId(task.getUserId());
        approval.setToolId(suspension.toolId());
        approval.setToolCode(suspension.toolCode());
        approval.setToolName(suspension.toolName());
        approval.setSideEffectClass(suspension.sideEffectClass());
        approval.setInputSchemaHash(suspension.inputSchemaHash());
        approval.setArgumentsSnapshotJson(safeArgsJson);
        approval.setArgumentsHash(suspension.argumentsHash());
        approval.setPolicyCheckLogId(policyLogId);
        approval.setStatus(ApprovalStatus.PENDING.name());
        approval.setExpiresAt(expiresAt);
        approval.setResumeCheckpointJson(checkpointJson);
        approval.setCreatedAt(suspendedAt);
        approval.setUpdatedAt(suspendedAt);
        if (approvalMapper.insertRequest(approval) != 1) {
            throw new IllegalStateException("Expected exactly one approval_request row to be inserted");
        }

        int updated = taskMapper.suspendRunningForApproval(
                taskId,
                observed.decisionTurnsUsed(),
                observed.toolCallsUsed(),
                usage.inputTokens(),
                usage.outputTokens(),
                usage.totalTokens(),
                usage.quality().name(),
                suspendedAt
        );
        if (updated != 1) {
            throw new IllegalStateException("Locked WAITING_APPROVAL transition was rejected");
        }

        JsonNode safeArgsSummary = payloadProjector.parse(safeArgsJson);
        ObjectNode eventPayload = objectMapper.createObjectNode();
        eventPayload.put("status", TaskStatus.WAITING_APPROVAL.name());
        eventPayload.put("approvalId", approval.getId().toString());
        eventPayload.put("stepId", Long.toString(suspension.stepId()));
        eventPayload.put("toolCode", suspension.toolCode());
        eventPayload.put("toolName", suspension.toolName());
        eventPayload.put("sideEffectClass", suspension.sideEffectClass());
        eventPayload.set("argumentsSummary", safeArgsSummary);
        eventPayload.put("expiresAt", expiresAt.toString());
        eventAppender.append(taskId, TaskEventType.APPROVAL_REQUIRED, eventPayload);
        return true;
    }

    /**
     * Decides one approval request under a task-first lock. Returns {@link DecisionOutcome#EXPIRED_NEEDS_COMMIT}
     * when a lazily-detected expiry must be committed in an independent transaction before throwing 409.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 5)
    public DecisionOutcome decideLocked(
            AuthenticatedUser currentUser,
            long approvalId,
            ApprovalStatus targetDecision,
            String comment
    ) {
        if (targetDecision != ApprovalStatus.APPROVED && targetDecision != ApprovalStatus.REJECTED) {
            throw new IllegalArgumentException("targetDecision must be APPROVED or REJECTED");
        }
        ApprovalRequestRecord lookup = approvalMapper.selectById(approvalId);
        if (lookup == null || !canAccess(currentUser, lookup)) {
            throw new BusinessException(ErrorCode.APPROVAL_NOT_FOUND, "Approval request not found");
        }

        // Consistent lock ordering across all 4-way competitors: agent_task FIRST, approval_request SECOND.
        AgentTask task = taskMapper.selectByIdForUpdate(lookup.getTaskId());
        ApprovalRequestRecord locked = approvalMapper.selectByIdForUpdate(approvalId);
        if (locked == null || task == null || !canAccess(currentUser, locked)) {
            throw new BusinessException(ErrorCode.APPROVAL_NOT_FOUND, "Approval request not found");
        }

        ApprovalStatus currentStatus = ApprovalStatus.valueOf(locked.getStatus());
        if (currentStatus == targetDecision) {
            // Idempotent repeat of the exact same decision: never re-enqueue or execute twice.
            return new DecisionOutcome(responseMapper.toResponse(locked), false, false, task.getId());
        }
        if (currentStatus == ApprovalStatus.EXPIRED) {
            throw new BusinessException(ErrorCode.APPROVAL_EXPIRED, "Approval request has expired");
        }
        if (currentStatus != ApprovalStatus.PENDING) {
            throw new BusinessException(
                    ErrorCode.APPROVAL_ALREADY_DECIDED,
                    "Approval request has already been decided with status " + currentStatus.name()
            );
        }

        OffsetDateTime decidedAt = now();
        if (!decidedAt.isBefore(locked.getExpiresAt())) {
            return new DecisionOutcome(null, true, false, task.getId());
        }

        if (!TaskStatus.WAITING_APPROVAL.name().equals(task.getStatus()) || task.getCancelRequestedAt() != null) {
            throw new BusinessException(
                    ErrorCode.APPROVAL_ALREADY_DECIDED,
                    "Associated task is no longer waiting for approval"
            );
        }

        String safeComment = sanitizeComment(comment);
        int approvalUpdated = approvalMapper.decidePending(
                approvalId,
                targetDecision.name(),
                currentUser.id(),
                safeComment,
                decidedAt
        );
        if (approvalUpdated != 1) {
            throw new BusinessException(ErrorCode.APPROVAL_ALREADY_DECIDED, "Approval request has already been decided");
        }

        int taskUpdated = taskMapper.resumeWaitingApprovalToQueued(task.getId(), decidedAt);
        if (taskUpdated != 1) {
            throw new IllegalStateException("Expected WAITING_APPROVAL task to transition to QUEUED");
        }

        ObjectNode eventPayload = objectMapper.createObjectNode();
        eventPayload.put("approvalId", locked.getId().toString());
        eventPayload.put("stepId", locked.getStepId().toString());
        eventPayload.put("toolCode", locked.getToolCode());
        eventPayload.put("decision", targetDecision.name());
        eventPayload.put("status", TaskStatus.QUEUED.name());
        if (safeComment != null) {
            eventPayload.put("comment", safeComment);
        }
        eventAppender.append(task.getId(), TaskEventType.APPROVAL_RESOLVED, eventPayload);

        locked.setStatus(targetDecision.name());
        locked.setDecisionBy(currentUser.id());
        locked.setDecisionComment(safeComment);
        locked.setDecidedAt(decidedAt);
        locked.setUpdatedAt(decidedAt);
        return new DecisionOutcome(responseMapper.toResponse(locked), false, true, task.getId());
    }

    /** Atomically expires one PENDING approval and its WAITING_APPROVAL task when expires_at <= now. */
    @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 5)
    public boolean expireIfStillPending(long taskId, long approvalId) {
        AgentTask task = taskMapper.selectByIdForUpdate(taskId);
        ApprovalRequestRecord locked = approvalMapper.selectByIdForUpdate(approvalId);
        if (task == null || locked == null) {
            return false;
        }
        if (!ApprovalStatus.PENDING.name().equals(locked.getStatus())) {
            return false;
        }
        OffsetDateTime expiredAt = now();
        if (expiredAt.isBefore(locked.getExpiresAt())) {
            return false;
        }
        if (!TaskStatus.WAITING_APPROVAL.name().equals(task.getStatus())) {
            return false;
        }

        if (approvalMapper.expirePending(approvalId, expiredAt) != 1) {
            return false;
        }
        stepMapper.failSuspendedStep(
                taskId,
                locked.getStepId(),
                "APPROVAL_EXPIRED",
                "Human approval window expired",
                expiredAt
        );
        if (taskMapper.expireWaitingApproval(taskId, expiredAt) != 1) {
            throw new IllegalStateException("Expected WAITING_APPROVAL task to expire");
        }

        ObjectNode resolvedPayload = objectMapper.createObjectNode();
        resolvedPayload.put("approvalId", locked.getId().toString());
        resolvedPayload.put("stepId", locked.getStepId().toString());
        resolvedPayload.put("toolCode", locked.getToolCode());
        resolvedPayload.put("decision", ApprovalStatus.EXPIRED.name());
        resolvedPayload.put("status", TaskStatus.TIMED_OUT.name());
        eventAppender.append(taskId, TaskEventType.APPROVAL_RESOLVED, resolvedPayload);

        ObjectNode timedOutPayload = objectMapper.createObjectNode();
        timedOutPayload.put("status", TaskStatus.TIMED_OUT.name());
        timedOutPayload.put("terminationReason", "APPROVAL_EXPIRED");
        eventAppender.append(taskId, TaskEventType.TASK_TIMED_OUT, timedOutPayload);
        return true;
    }

    /** Joins the caller's locked cancel transaction when agent_task is WAITING_APPROVAL. */
    @Transactional(propagation = Propagation.MANDATORY)
    public AgentTask cancelWaitingApprovalLocked(AgentTask lockedTask, long userId, OffsetDateTime cancelledAt) {
        ApprovalRequestRecord pending = approvalMapper.selectPendingByTaskId(lockedTask.getId());
        ApprovalRequestRecord lockedApproval = pending == null
                ? null
                : approvalMapper.selectByIdForUpdate(pending.getId());
        if (taskMapper.cancelWaitingApproval(lockedTask.getId(), cancelledAt) != 1) {
            return null;
        }
        if (lockedApproval != null && ApprovalStatus.PENDING.name().equals(lockedApproval.getStatus())) {
            approvalMapper.cancelPending(lockedApproval.getId(), userId, cancelledAt);
            stepMapper.failSuspendedStep(
                    lockedTask.getId(),
                    lockedApproval.getStepId(),
                    "USER_CANCELLED",
                    "Task cancelled while awaiting human approval",
                    cancelledAt
            );
            ObjectNode resolvedPayload = objectMapper.createObjectNode();
            resolvedPayload.put("approvalId", lockedApproval.getId().toString());
            resolvedPayload.put("stepId", lockedApproval.getStepId().toString());
            resolvedPayload.put("toolCode", lockedApproval.getToolCode());
            resolvedPayload.put("decision", ApprovalStatus.CANCELLED.name());
            resolvedPayload.put("status", TaskStatus.CANCELLED.name());
            eventAppender.append(lockedTask.getId(), TaskEventType.APPROVAL_RESOLVED, resolvedPayload);
        }
        ObjectNode cancelPayload = objectMapper.createObjectNode();
        cancelPayload.put("status", TaskStatus.CANCELLED.name());
        cancelPayload.put("terminationReason", "USER_CANCELLED");
        long lastSeq = eventAppender.append(lockedTask.getId(), TaskEventType.TASK_CANCELLED, cancelPayload);

        AgentTask updated = taskMapper.selectOwnedById(lockedTask.getId(), userId);
        if (updated != null) {
            updated.setLastEventSequence(lastSeq);
        }
        return updated;
    }

    /**
     * Joins the caller's QUEUED-termination transaction (user cancel or dispatch rejection) and closes
     * any suspended step of an already-resumed task so terminal Trace/Episode has no RUNNING records.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public int closeSuspendedStepsOnQueuedTermination(
            long taskId, String errorCode, String errorMessage, OffsetDateTime endedAt) {
        return stepMapper.failAllRunningStepsOfQueuedTerminatedTask(taskId, errorCode, errorMessage, endedAt);
    }

    /** Claims at most once the APPROVED/REJECTED approval driving a resumed task execution. */
    @Transactional(propagation = Propagation.REQUIRES_NEW, timeout = 5)
    public TaskResumeContext claimResumeContext(long taskId) {
        ApprovalRequestRecord record = approvalMapper.claimPendingResumeForTask(taskId, now());
        if (record == null) {
            return null;
        }
        try {
            ApprovalResumeCheckpoint checkpoint = objectMapper.readValue(
                    record.getResumeCheckpointJson(),
                    ApprovalResumeCheckpoint.class
            );
            JsonNode argsSnapshot = objectMapper.readTree(record.getArgumentsSnapshotJson());
            return new TaskResumeContext(
                    record.getId(),
                    ApprovalStatus.valueOf(record.getStatus()),
                    record.getDecisionComment(),
                    record.getStepId(),
                    record.getToolId(),
                    record.getToolCode(),
                    record.getInputSchemaHash(),
                    argsSnapshot,
                    record.getArgumentsHash(),
                    checkpoint
            );
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Persisted approval resume checkpoint is invalid", ex);
        }
    }

    public static boolean canAccess(AuthenticatedUser user, ApprovalRequestRecord record) {
        if (user == null || user.id() == null || record == null) {
            return false;
        }
        return Objects.equals(user.id(), record.getUserId()) || "ADMIN".equalsIgnoreCase(user.role());
    }

    private String sanitizeComment(String comment) {
        if (comment == null) {
            return null;
        }
        String trimmed = comment.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() > 500) {
            throw new BusinessException(ErrorCode.COMMON_PARAM_INVALID, "comment must be at most 500 characters");
        }
        return payloadProjector.projectText(trimmed);
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Approval payload JSON could not be serialized", ex);
        }
    }

    private OffsetDateTime now() {
        return OffsetDateTime.now(clock);
    }

    public record DecisionOutcome(
            ApprovalResponse response,
            boolean expiredNeedsCommit,
            boolean shouldDispatch,
            long taskId
    ) {
    }
}
