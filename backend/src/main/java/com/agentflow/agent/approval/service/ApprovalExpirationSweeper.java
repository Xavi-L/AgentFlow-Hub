package com.agentflow.agent.approval.service;

import com.agentflow.agent.approval.TaskApprovalProperties;
import com.agentflow.agent.approval.model.ApprovalRequestRecord;
import com.agentflow.agent.approval.repository.ApprovalRequestMapper;
import com.agentflow.agent.task.recovery.TaskExecutionAdmission;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** Periodically settles expired PENDING approval requests into TIMED_OUT / APPROVAL_EXPIRED. */
@Component
public class ApprovalExpirationSweeper {
    private static final Logger log = LoggerFactory.getLogger(ApprovalExpirationSweeper.class);

    private final TaskExecutionAdmission admission;
    private final ApprovalRequestMapper approvalMapper;
    private final ApprovalTransactionService transactions;
    private final TaskApprovalProperties properties;
    private final Clock clock;

    public ApprovalExpirationSweeper(
            TaskExecutionAdmission admission,
            ApprovalRequestMapper approvalMapper,
            ApprovalTransactionService transactions,
            TaskApprovalProperties properties,
            Clock clock
    ) {
        this.admission = Objects.requireNonNull(admission, "admission must not be null");
        this.approvalMapper = Objects.requireNonNull(approvalMapper, "approvalMapper must not be null");
        this.transactions = Objects.requireNonNull(transactions, "transactions must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Scheduled(fixedDelayString = "${agentflow.task.approval.expiration-sweep-interval-ms:5000}")
    public int sweepExpiredApprovals() {
        if (!admission.isReady()) {
            return 0;
        }
        List<ApprovalRequestRecord> expired = approvalMapper.selectExpiredPending(
                OffsetDateTime.now(clock),
                properties.getExpirationSweepBatchSize()
        );
        int settled = 0;
        for (ApprovalRequestRecord candidate : expired) {
            try {
                if (transactions.expireIfStillPending(candidate.getTaskId(), candidate.getId())) {
                    settled++;
                }
            } catch (RuntimeException ex) {
                log.warn("Failed to expire approval {} for task {}: {}",
                        candidate.getId(), candidate.getTaskId(), ex.getClass().getSimpleName());
            }
        }
        return settled;
    }
}
