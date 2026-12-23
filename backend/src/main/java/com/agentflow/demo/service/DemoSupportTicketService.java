package com.agentflow.demo.service;

import com.agentflow.demo.dto.DemoSupportTicketResponse;
import com.agentflow.demo.model.DemoSupportTicket;
import com.agentflow.demo.repository.DemoSupportTicketMapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** Idempotent creation service backing the V1.2 controlled demo write tool. */
@Service
public class DemoSupportTicketService {
    private final DemoSupportTicketMapper mapper;
    private final Clock clock;

    public DemoSupportTicketService(DemoSupportTicketMapper mapper, Clock clock) {
        this.mapper = Objects.requireNonNull(mapper, "mapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public DemoSupportTicketResponse createIdempotent(
            long userId,
            long taskId,
            String idempotencyKey,
            String orderNo,
            String issueType,
            String summary
    ) {
        if (userId <= 0 || taskId <= 0) {
            throw new IllegalArgumentException("userId and taskId must be positive");
        }
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("idempotencyKey must not be blank");
        }
        DemoSupportTicket candidate = new DemoSupportTicket();
        candidate.setId(IdWorker.getId());
        candidate.setIdempotencyKey(idempotencyKey.trim());
        candidate.setUserId(userId);
        candidate.setTaskId(taskId);
        candidate.setOrderNo(orderNo.trim());
        candidate.setIssueType(issueType.trim());
        candidate.setSummary(summary.trim());
        candidate.setStatus("OPEN");
        candidate.setCreatedAt(OffsetDateTime.now(clock));

        int inserted = mapper.insertIdempotent(candidate);
        DemoSupportTicket persisted = mapper.selectByIdempotencyKey(candidate.getIdempotencyKey());
        if (persisted == null) {
            throw new IllegalStateException("Expected persisted demo_support_ticket row");
        }
        return new DemoSupportTicketResponse(
                persisted.getId().toString(),
                persisted.getIdempotencyKey(),
                persisted.getOrderNo(),
                persisted.getIssueType(),
                persisted.getSummary(),
                persisted.getStatus(),
                inserted == 1,
                persisted.getCreatedAt()
        );
    }
}
