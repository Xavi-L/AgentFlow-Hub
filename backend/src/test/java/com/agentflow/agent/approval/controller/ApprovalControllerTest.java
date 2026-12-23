package com.agentflow.agent.approval.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.agentflow.agent.approval.dto.ApprovalResponse;
import com.agentflow.agent.approval.service.ApprovalService;
import com.agentflow.common.api.PageResult;
import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.common.error.GlobalExceptionHandler;
import com.agentflow.common.web.TraceIdFilter;
import com.agentflow.user.security.AuthenticatedUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

class ApprovalControllerTest {
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules()
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
    private final AuthenticatedUser owner = new AuthenticatedUser(101L, "alice", "Alice", "USER");

    @Test
    void shouldListGetApproveAndRejectApprovals() throws Exception {
        ApprovalService service = Mockito.mock(ApprovalService.class);
        ApprovalResponse pending = sample("PENDING", null);
        ApprovalResponse approved = sample("APPROVED", "looks good");
        ApprovalResponse rejected = sample("REJECTED", "not needed");

        when(service.list(eq(owner), eq("PENDING"), any()))
                .thenReturn(PageResult.of(List.of(pending), 1, 20, 1));
        when(service.get(owner, 9001L)).thenReturn(pending);
        when(service.approve(owner, 9001L, "looks good")).thenReturn(approved);
        when(service.approve(owner, 9001L, null)).thenReturn(approved);
        when(service.reject(owner, 9001L, "not needed")).thenReturn(rejected);

        MockMvc mvc = mockMvc(service);

        mvc.perform(get("/api/v1/approvals").param("status", "PENDING"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.data.items[0].approvalId").value("9001"))
                .andExpect(jsonPath("$.data.items[0].status").value("PENDING"));

        mvc.perform(get("/api/v1/approvals/9001"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.toolCode").value("payment_issue_ticket_create"));

        mvc.perform(post("/api/v1/approvals/9001/approve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"comment\":\"looks good\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("APPROVED"))
                .andExpect(jsonPath("$.data.decisionComment").value("looks good"));

        mvc.perform(post("/api/v1/approvals/9001/approve"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("APPROVED"));

        mvc.perform(post("/api/v1/approvals/9001/reject")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"comment\":\"not needed\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("REJECTED"));

        verify(service).approve(owner, 9001L, "looks good");
        verify(service).approve(owner, 9001L, null);
        verify(service).reject(owner, 9001L, "not needed");
    }

    @Test
    void shouldRejectUnknownFieldsAndMapDomainErrors() throws Exception {
        ApprovalService service = Mockito.mock(ApprovalService.class);
        when(service.get(owner, 9999L)).thenThrow(new BusinessException(ErrorCode.APPROVAL_NOT_FOUND));
        when(service.approve(owner, 9002L, null)).thenThrow(new BusinessException(ErrorCode.APPROVAL_EXPIRED));
        when(service.reject(owner, 9003L, null)).thenThrow(new BusinessException(ErrorCode.APPROVAL_ALREADY_DECIDED));

        MockMvc mvc = mockMvc(service);

        mvc.perform(post("/api/v1/approvals/9001/approve")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"comment\":\"ok\",\"extra\":true}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("COMMON_REQUEST_BODY_INVALID"));

        mvc.perform(get("/api/v1/approvals/9999"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("APPROVAL_NOT_FOUND"));

        mvc.perform(post("/api/v1/approvals/9002/approve"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("APPROVAL_EXPIRED"));

        mvc.perform(post("/api/v1/approvals/9003/reject"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("APPROVAL_ALREADY_DECIDED"));
    }

    private ApprovalResponse sample(String status, String comment) throws Exception {
        OffsetDateTime now = OffsetDateTime.of(2026, 12, 22, 12, 0, 0, 0, ZoneOffset.UTC);
        return new ApprovalResponse(
                "9001", "8001", "7001", "300000000000000001",
                "payment_issue_ticket_create", "Payment Issue Ticket Create", "IDEMPOTENT_WRITE",
                mapper.readTree("{\"orderNo\":\"order_1024\",\"issueType\":\"PAYMENT_TIMEOUT\",\"summary\":\"Gateway timeout\"}"),
                "a".repeat(64), "6001", status,
                "PENDING".equals(status) ? null : "101", comment,
                "PENDING".equals(status) ? null : now.plusSeconds(5),
                now.plusSeconds(900), now, now
        );
    }

    private MockMvc mockMvc(ApprovalService service) {
        return MockMvcBuilders.standaloneSetup(new ApprovalController(service))
                .addPlaceholderValue("agentflow.api.prefix", "/api/v1")
                .setControllerAdvice(new GlobalExceptionHandler())
                .addFilters(new TraceIdFilter())
                .setCustomArgumentResolvers(new HandlerMethodArgumentResolver() {
                    @Override
                    public boolean supportsParameter(MethodParameter parameter) {
                        return parameter.hasParameterAnnotation(AuthenticationPrincipal.class);
                    }

                    @Override
                    public Object resolveArgument(MethodParameter parameter, ModelAndViewContainer mavContainer,
                                                  NativeWebRequest webRequest, WebDataBinderFactory binderFactory) {
                        return owner;
                    }
                })
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mapper))
                .build();
    }
}
