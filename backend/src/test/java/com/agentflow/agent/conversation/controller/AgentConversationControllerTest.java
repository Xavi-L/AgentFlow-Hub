package com.agentflow.agent.conversation.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.agentflow.agent.conversation.dto.ConversationSummaryResponse;
import com.agentflow.agent.conversation.dto.CreateConversationRequest;
import com.agentflow.agent.conversation.dto.UpdateConversationRequest;
import com.agentflow.agent.conversation.service.AgentConversationService;
import com.agentflow.agent.task.dto.AgentTaskResponse;
import com.agentflow.agent.task.dto.CreateAgentTaskRequest;
import com.agentflow.agent.task.dto.TaskConversationResponse;
import com.agentflow.agent.task.service.AgentTaskRestService;
import com.agentflow.agent.task.service.AgentTaskRestService.CreateTaskResponse;
import com.agentflow.common.error.GlobalExceptionHandler;
import com.agentflow.common.web.TraceIdFilter;
import com.agentflow.user.security.AuthenticatedUser;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.time.OffsetDateTime;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class AgentConversationControllerTest {
    private final AgentConversationService conversationService = mock(AgentConversationService.class);
    private final AgentTaskRestService taskRestService = mock(AgentTaskRestService.class);

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void shouldCreateConversationAndRejectUnknownFields() throws Exception {
        AuthenticatedUser owner = authenticate();
        OffsetDateTime now = OffsetDateTime.now();
        when(conversationService.create(eq(owner), eq(301L), any()))
                .thenReturn(new ConversationSummaryResponse("7001", "301", "订单排查", "ACTIVE", 0, null, false, null, now, now));

        MockMvc mvc = mockMvc();
        mvc.perform(post("/api/v1/agents/301/conversations")
                        .contentType("application/json")
                        .content("{\"title\":\"订单排查\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.data.conversationId").value("7001"))
                .andExpect(jsonPath("$.data.title").value("订单排查"));

        verify(conversationService).create(owner, 301L, new CreateConversationRequest("订单排查"));

        for (String badBody : List.of(
                "{\"title\":123}",
                "{\"title\":\"a\",\"userId\":999}",
                "{\"title\":\"a\",\"title\":\"b\"}",
                "{\"title\":\"a\"} {\"extra\":true}"
        )) {
            mvc.perform(post("/api/v1/agents/301/conversations")
                            .contentType("application/json")
                            .content(badBody))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("COMMON_REQUEST_BODY_INVALID"));
        }
    }

    @Test
    void shouldValidatePatchAllowlist() throws Exception {
        AuthenticatedUser owner = authenticate();
        OffsetDateTime now = OffsetDateTime.now();
        when(conversationService.update(eq(owner), eq(7001L), any()))
                .thenReturn(new ConversationSummaryResponse("7001", "301", "已归档", "ARCHIVED", 1, "8001", false, null, now, now));

        MockMvc mvc = mockMvc();
        mvc.perform(patch("/api/v1/conversations/7001")
                        .contentType("application/json")
                        .content("{\"title\":\"已归档\",\"status\":\"ARCHIVED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("ARCHIVED"));

        verify(conversationService).update(owner, 7001L, new UpdateConversationRequest(true, "已归档", true, "ARCHIVED"));

        for (String badBody : List.of(
                "{\"status\":null}",
                "{\"title\":null}",
                "{\"turnCount\":9}",
                "{\"status\":\"ACTIVE\",\"status\":\"ARCHIVED\"}"
        )) {
            mvc.perform(patch("/api/v1/conversations/7001")
                            .contentType("application/json")
                            .content(badBody))
                    .andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.code").value("COMMON_REQUEST_BODY_INVALID"));
        }
    }

    @Test
    void shouldDelegateConversationTaskCreationAndRejectPathBodyConversationMismatch() throws Exception {
        AuthenticatedUser owner = authenticate();
        when(conversationService.resolveOwnedAgentId(owner, 7001L)).thenReturn(301L);
        when(taskRestService.create(eq(owner), eq(301L), eq("conv-key-1"),
                eq(new CreateAgentTaskRequest("order_1024", null, 7001L))))
                .thenReturn(new CreateTaskResponse(task("8002", "7001", 2), true));

        MockMvc mvc = mockMvc();
        mvc.perform(post("/api/v1/conversations/7001/tasks")
                        .header("Idempotency-Key", "conv-key-1")
                        .contentType("application/json")
                        .content("{\"userInput\":\"order_1024\"}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.data.taskId").value("8002"))
                .andExpect(jsonPath("$.data.conversation.conversationId").value("7001"))
                .andExpect(jsonPath("$.data.conversation.turnIndex").value(2));

        mvc.perform(post("/api/v1/conversations/7001/tasks")
                        .header("Idempotency-Key", "conv-key-2")
                        .contentType("application/json")
                        .content("{\"userInput\":\"order_1024\",\"conversationId\":\"7002\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("COMMON_PARAM_INVALID"));
        verifyNoInteractions(mock(AgentTaskRestService.class));
    }

    private MockMvc mockMvc() {
        return MockMvcBuilders.standaloneSetup(new AgentConversationController(conversationService, taskRestService))
                .addPlaceholderValue("agentflow.api.prefix", "/api/v1")
                .setControllerAdvice(new GlobalExceptionHandler())
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .addFilters(new TraceIdFilter())
                .build();
    }

    private static AuthenticatedUser authenticate() {
        AuthenticatedUser owner = new AuthenticatedUser(42L, "owner", "Owner", "USER");
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(owner, null, List.of())
        );
        return owner;
    }

    private static AgentTaskResponse task(String taskId, String conversationId, int turnIndex) {
        return new AgentTaskResponse(
                taskId, "301", "QUEUED", null, null, "order_1024",
                6, 4, 8000, 2000, 0, 0, 0, 0, 0, "UNKNOWN",
                null, JsonNodeFactory.instance.arrayNode(), null, null,
                null, null, null, 1L, OffsetDateTime.now(), OffsetDateTime.now(),
                null, null, new TaskConversationResponse(conversationId, turnIndex)
        );
    }
}
