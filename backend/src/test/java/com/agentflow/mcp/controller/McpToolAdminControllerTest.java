package com.agentflow.mcp.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.common.error.GlobalExceptionHandler;
import com.agentflow.common.web.TraceIdFilter;
import com.agentflow.mcp.dto.McpToolView;
import com.agentflow.mcp.service.McpToolGovernanceService;
import com.agentflow.user.security.AuthenticatedUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.time.OffsetDateTime;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class McpToolAdminControllerTest {

    private static final long TOOL_ID = 20L;
    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-11-30T00:00:00Z");

    private final ObjectMapper objectMapper = new ObjectMapper();

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void shouldEnableATool() throws Exception {
        McpToolGovernanceService service = Mockito.mock(McpToolGovernanceService.class);
        AuthenticatedUser currentUser = authenticate("ADMIN");
        when(service.enableMcpTool(currentUser, TOOL_ID)).thenReturn(toolView("ACTIVE", false));

        mockMvc(service)
                .perform(post("/api/v1/tools/{toolId}/enable", TOOL_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.message").value("MCP tool enabled"))
                .andExpect(jsonPath("$.data.id").value("20"))
                .andExpect(jsonPath("$.data.status").value("ACTIVE"))
                .andExpect(jsonPath("$.data.readonly").value(true))
                .andExpect(jsonPath("$.data.config").doesNotExist());

        verify(service).enableMcpTool(currentUser, TOOL_ID);
    }

    @Test
    void shouldDisableATool() throws Exception {
        McpToolGovernanceService service = Mockito.mock(McpToolGovernanceService.class);
        AuthenticatedUser currentUser = authenticate("ADMIN");
        when(service.disableMcpTool(currentUser, TOOL_ID)).thenReturn(toolView("DISABLED", false));

        mockMvc(service)
                .perform(post("/api/v1/tools/{toolId}/disable", TOOL_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("MCP tool disabled"))
                .andExpect(jsonPath("$.data.status").value("DISABLED"));

        verify(service).disableMcpTool(currentUser, TOOL_ID);
    }

    @Test
    void shouldAcceptDriftAndKeepTheToolDisabled() throws Exception {
        McpToolGovernanceService service = Mockito.mock(McpToolGovernanceService.class);
        AuthenticatedUser currentUser = authenticate("ADMIN");
        when(service.acceptDrift(currentUser, TOOL_ID)).thenReturn(toolView("DISABLED", false));

        mockMvc(service)
                .perform(post("/api/v1/tools/{toolId}/accept-drift", TOOL_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("MCP tool drift accepted"))
                .andExpect(jsonPath("$.data.status").value("DISABLED"))
                .andExpect(jsonPath("$.data.schemaDrifted").value(false));

        verify(service).acceptDrift(currentUser, TOOL_ID);
    }

    @Test
    void shouldMapNonAdminAccessDeniedTo403() throws Exception {
        McpToolGovernanceService service = Mockito.mock(McpToolGovernanceService.class);
        AuthenticatedUser currentUser = authenticate("USER");
        when(service.enableMcpTool(currentUser, TOOL_ID))
                .thenThrow(new BusinessException(ErrorCode.AUTH_ACCESS_DENIED));

        mockMvc(service)
                .perform(post("/api/v1/tools/{toolId}/enable", TOOL_ID))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AUTH_ACCESS_DENIED"));

        verify(service).enableMcpTool(currentUser, TOOL_ID);
    }

    @Test
    void shouldMapUnhandledSchemaDriftTo409() throws Exception {
        McpToolGovernanceService service = Mockito.mock(McpToolGovernanceService.class);
        authenticate("ADMIN");
        when(service.enableMcpTool(any(), eq(TOOL_ID)))
                .thenThrow(new BusinessException(ErrorCode.MCP_TOOL_SCHEMA_DRIFT));

        mockMvc(service)
                .perform(post("/api/v1/tools/{toolId}/enable", TOOL_ID))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("MCP_TOOL_SCHEMA_DRIFT"));
    }

    @Test
    void shouldMapADisabledServerTo409() throws Exception {
        McpToolGovernanceService service = Mockito.mock(McpToolGovernanceService.class);
        authenticate("ADMIN");
        when(service.enableMcpTool(any(), eq(TOOL_ID)))
                .thenThrow(new BusinessException(ErrorCode.MCP_SERVER_DISABLED));

        mockMvc(service)
                .perform(post("/api/v1/tools/{toolId}/enable", TOOL_ID))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("MCP_SERVER_DISABLED"));
    }

    @Test
    void shouldMapANonMcpToolTo409() throws Exception {
        McpToolGovernanceService service = Mockito.mock(McpToolGovernanceService.class);
        authenticate("ADMIN");
        when(service.disableMcpTool(any(), eq(TOOL_ID)))
                .thenThrow(new BusinessException(ErrorCode.MCP_TOOL_NOT_MCP));

        mockMvc(service)
                .perform(post("/api/v1/tools/{toolId}/disable", TOOL_ID))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("MCP_TOOL_NOT_MCP"));
    }

    @Test
    void shouldMapAnUnsupportedSchemaTo422() throws Exception {
        McpToolGovernanceService service = Mockito.mock(McpToolGovernanceService.class);
        authenticate("ADMIN");
        when(service.enableMcpTool(any(), eq(TOOL_ID)))
                .thenThrow(new BusinessException(ErrorCode.MCP_TOOL_SCHEMA_UNSUPPORTED));

        mockMvc(service)
                .perform(post("/api/v1/tools/{toolId}/enable", TOOL_ID))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.code").value("MCP_TOOL_SCHEMA_UNSUPPORTED"));
    }

    private MockMvc mockMvc(McpToolGovernanceService service) {
        ObjectMapper mvcObjectMapper = new ObjectMapper().findAndRegisterModules()
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        return MockMvcBuilders.standaloneSetup(new McpToolAdminController(service))
                .addPlaceholderValue("agentflow.api.prefix", "/api/v1")
                .setControllerAdvice(new GlobalExceptionHandler())
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .addFilters(new TraceIdFilter())
                .setMessageConverters(new MappingJackson2HttpMessageConverter(mvcObjectMapper))
                .build();
    }

    private static AuthenticatedUser authenticate(String role) {
        AuthenticatedUser currentUser = new AuthenticatedUser(101L, "operator", "Operator", role);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(currentUser, "test", List.of())
        );
        return currentUser;
    }

    private McpToolView toolView(String status, boolean schemaDrifted) {
        try {
            return new McpToolView(
                    "20",
                    "10",
                    "mcp__demo__payment_channel_status_query",
                    "Payment channel status",
                    "Returns channel health",
                    "MCP",
                    "payment_channel_status_query",
                    status,
                    true,
                    schemaDrifted,
                    false,
                    "mcp-v1:1234567890ab",
                    "hash",
                    null,
                    objectMapper.readTree("""
                            {"type":"object","properties":{"channelCode":{"type":"string"}}}
                            """),
                    null,
                    null,
                    5000,
                    0,
                    NOW,
                    NOW,
                    NOW
            );
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }
}
