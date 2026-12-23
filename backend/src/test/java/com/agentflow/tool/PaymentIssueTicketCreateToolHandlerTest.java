package com.agentflow.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import com.agentflow.demo.dto.DemoSupportTicketResponse;
import com.agentflow.demo.service.DemoSupportTicketService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

class PaymentIssueTicketCreateToolHandlerTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void shouldCreateIdempotentlyWithTaskStepContextAndRejectStandaloneCalls() throws Exception {
        DemoSupportTicketService service = Mockito.mock(DemoSupportTicketService.class);
        PaymentIssueTicketCreateToolHandler handler = new PaymentIssueTicketCreateToolHandler(service, mapper);
        JsonNode args = mapper.readTree("""
                {"orderNo":"order_1024","issueType":"PAYMENT_TIMEOUT","summary":"Gateway timeout on order_1024"}
                """);

        assertThatThrownBy(() -> handler.execute(args))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("task-scoped");

        OffsetDateTime createdAt = OffsetDateTime.of(2026, 12, 22, 12, 0, 0, 0, ZoneOffset.UTC);
        when(service.createIdempotent(
                eq(10L), eq(20L), eq("task:20:step:30"),
                eq("order_1024"), eq("PAYMENT_TIMEOUT"), eq("Gateway timeout on order_1024")
        )).thenReturn(new DemoSupportTicketResponse(
                "5001", "task:20:step:30", "order_1024", "PAYMENT_TIMEOUT",
                "Gateway timeout on order_1024", "OPEN", true, createdAt
        ));

        BuiltinToolHandler.HandlerResult result = handler.execute(
                args, BuiltinToolExecutionContext.forTaskStep(10L, 20L, 30L)
        );
        assertThat(result.summary()).contains("#5001").contains("order_1024");
        assertThat(result.data().path("ticketId").asText()).isEqualTo("5001");
        assertThat(result.data().path("idempotencyKey").asText()).isEqualTo("task:20:step:30");
        assertThat(result.data().path("created").asBoolean()).isTrue();
    }
}
