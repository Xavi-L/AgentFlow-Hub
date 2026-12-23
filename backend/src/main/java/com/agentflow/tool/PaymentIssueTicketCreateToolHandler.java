package com.agentflow.tool;

import com.agentflow.demo.dto.DemoSupportTicketResponse;
import com.agentflow.demo.service.DemoSupportTicketService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.Objects;
import org.springframework.stereotype.Component;

/** Controlled V1.2 built-in idempotent write tool handler backed by {@code demo_support_ticket}. */
@Component
public class PaymentIssueTicketCreateToolHandler implements BuiltinToolHandler {
    private final DemoSupportTicketService ticketService;
    private final ObjectMapper objectMapper;

    public PaymentIssueTicketCreateToolHandler(
            DemoSupportTicketService ticketService,
            ObjectMapper objectMapper
    ) {
        this.ticketService = Objects.requireNonNull(ticketService, "ticketService must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    @Override
    public HandlerResult execute(JsonNode arguments) {
        throw new IllegalStateException("payment_issue_ticket_create requires a task-scoped execution context");
    }

    public HandlerResult execute(JsonNode arguments, BuiltinToolExecutionContext context) {
        Objects.requireNonNull(arguments, "arguments must not be null");
        Objects.requireNonNull(context, "context must not be null");
        String orderNo = arguments.path("orderNo").textValue();
        String issueType = arguments.path("issueType").textValue();
        String summary = arguments.path("summary").textValue();
        DemoSupportTicketResponse ticket = ticketService.createIdempotent(
                context.userId(),
                context.taskId(),
                context.idempotencyKey(),
                orderNo,
                issueType,
                summary
        );
        ObjectNode data = objectMapper.createObjectNode();
        data.put("ticketId", ticket.ticketId());
        data.put("idempotencyKey", ticket.idempotencyKey());
        data.put("orderNo", ticket.orderNo());
        data.put("issueType", ticket.issueType());
        data.put("summary", ticket.summary());
        data.put("status", ticket.status());
        data.put("created", ticket.created());
        data.put("createdAt", ticket.createdAt().toString());
        String textSummary = ticket.created()
                ? "Created payment support ticket #%s (%s) for order %s with issue type %s."
                .formatted(ticket.ticketId(), ticket.status(), ticket.orderNo(), ticket.issueType())
                : "Reused existing idempotent payment support ticket #%s (%s) for order %s."
                .formatted(ticket.ticketId(), ticket.status(), ticket.orderNo());
        return new HandlerResult(textSummary, data);
    }
}
