package com.agentflow.agent.approval.service;

import com.agentflow.agent.approval.dto.ApprovalResponse;
import com.agentflow.agent.approval.model.ApprovalRequestRecord;
import com.agentflow.agent.approval.model.ApprovalStatus;
import com.agentflow.agent.approval.repository.ApprovalRequestMapper;
import com.agentflow.agent.task.dispatch.AfterCommitTaskDispatchCoordinator;
import com.agentflow.agent.task.recovery.TaskExecutionAdmission;
import com.agentflow.common.api.PageRequest;
import com.agentflow.common.api.PageResult;
import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.user.security.AuthenticatedUser;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Public application boundary for listing, inspecting, approving, and rejecting approvals. */
@Service
public class ApprovalService {
    private final ApprovalRequestMapper approvalMapper;
    private final ApprovalTransactionService transactions;
    private final ApprovalResponseMapper responseMapper;
    private final AfterCommitTaskDispatchCoordinator dispatchCoordinator;
    private final TaskExecutionAdmission admission;

    public ApprovalService(
            ApprovalRequestMapper approvalMapper,
            ApprovalTransactionService transactions,
            ApprovalResponseMapper responseMapper,
            AfterCommitTaskDispatchCoordinator dispatchCoordinator,
            TaskExecutionAdmission admission
    ) {
        this.approvalMapper = Objects.requireNonNull(approvalMapper, "approvalMapper must not be null");
        this.transactions = Objects.requireNonNull(transactions, "transactions must not be null");
        this.responseMapper = Objects.requireNonNull(responseMapper, "responseMapper must not be null");
        this.dispatchCoordinator = Objects.requireNonNull(dispatchCoordinator, "dispatchCoordinator must not be null");
        this.admission = Objects.requireNonNull(admission, "admission must not be null");
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public PageResult<ApprovalResponse> list(
            AuthenticatedUser currentUser,
            String statusFilter,
            PageRequest pageRequest
    ) {
        requireUser(currentUser);
        String normalizedStatus = normalizeStatusFilter(statusFilter);
        PageRequest page = pageRequest == null ? new PageRequest() : pageRequest;
        long offset = (long) (page.getPage() - 1) * page.getPageSize();
        Long scopeUserId = "ADMIN".equalsIgnoreCase(currentUser.role()) ? null : currentUser.id();
        List<ApprovalResponse> items = approvalMapper.selectPage(
                        scopeUserId,
                        normalizedStatus,
                        page.getPageSize(),
                        offset
                ).stream()
                .map(responseMapper::toResponse)
                .toList();
        long total = approvalMapper.countPage(scopeUserId, normalizedStatus);
        return PageResult.of(items, page.getPage(), page.getPageSize(), total);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true)
    public ApprovalResponse get(AuthenticatedUser currentUser, Long approvalId) {
        requireUser(currentUser);
        positiveId(approvalId, "approvalId");
        ApprovalRequestRecord record = approvalMapper.selectById(approvalId);
        if (record == null || !ApprovalTransactionService.canAccess(currentUser, record)) {
            throw new BusinessException(ErrorCode.APPROVAL_NOT_FOUND, "Approval request not found");
        }
        return responseMapper.toResponse(record);
    }

    public ApprovalResponse approve(AuthenticatedUser currentUser, Long approvalId, String comment) {
        return decide(currentUser, approvalId, ApprovalStatus.APPROVED, comment);
    }

    public ApprovalResponse reject(AuthenticatedUser currentUser, Long approvalId, String comment) {
        return decide(currentUser, approvalId, ApprovalStatus.REJECTED, comment);
    }

    private ApprovalResponse decide(
            AuthenticatedUser currentUser,
            Long approvalId,
            ApprovalStatus decision,
            String comment
    ) {
        requireUser(currentUser);
        positiveId(approvalId, "approvalId");
        admission.requireReady();
        ApprovalTransactionService.DecisionOutcome outcome =
                transactions.decideLocked(currentUser, approvalId, decision, comment);
        if (outcome.expiredNeedsCommit()) {
            // Commit expiration durably in its own transaction before reporting 409 APPROVAL_EXPIRED.
            transactions.expireIfStillPending(outcome.taskId(), approvalId);
            throw new BusinessException(ErrorCode.APPROVAL_EXPIRED, "Approval request has expired");
        }
        if (outcome.shouldDispatch()) {
            dispatchCoordinator.dispatchCommitted(outcome.taskId());
        }
        return outcome.response();
    }

    private static String normalizeStatusFilter(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        try {
            return ApprovalStatus.valueOf(normalized).name();
        } catch (IllegalArgumentException ex) {
            throw new BusinessException(ErrorCode.COMMON_PARAM_INVALID, "Unsupported approval status filter");
        }
    }

    private static void requireUser(AuthenticatedUser user) {
        if (user == null || user.id() == null || user.id() <= 0) {
            throw new BusinessException(ErrorCode.AUTH_UNAUTHENTICATED, "Authentication required");
        }
    }

    private static void positiveId(Long id, String label) {
        if (id == null || id <= 0) {
            throw new BusinessException(ErrorCode.COMMON_PARAM_INVALID, label + " must be positive");
        }
    }
}
