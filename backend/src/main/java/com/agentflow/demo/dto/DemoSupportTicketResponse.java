package com.agentflow.demo.dto;

import java.time.OffsetDateTime;

/** Public safe projection of one idempotently created demo payment issue support ticket. */
public record DemoSupportTicketResponse(
        String ticketId,
        String idempotencyKey,
        String orderNo,
        String issueType,
        String summary,
        String status,
        boolean created,
        OffsetDateTime createdAt
) {
}
