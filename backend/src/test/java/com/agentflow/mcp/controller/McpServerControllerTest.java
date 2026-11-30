package com.agentflow.mcp.controller;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.agentflow.common.api.PageRequest;
import com.agentflow.common.api.PageResult;
import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.common.error.GlobalExceptionHandler;
import com.agentflow.common.web.TraceIdFilter;
import com.agentflow.mcp.dto.CreateMcpServerRequest;
import com.agentflow.mcp.dto.McpServerView;
import com.agentflow.mcp.dto.McpSyncItemView;
import com.agentflow.mcp.dto.McpSyncResult;
import com.agentflow.mcp.dto.McpToolCountsView;
import com.agentflow.mcp.dto.McpToolView;
import com.agentflow.mcp.dto.UpdateMcpServerRequest;
import com.agentflow.mcp.service.McpServerService;
import com.agentflow.mcp.service.McpToolGovernanceService;
import com.agentflow.mcp.service.McpToolSyncService;
import com.agentflow.user.security.AuthenticatedUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.time.OffsetDateTime;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.http.MediaType;
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

class McpServerControllerTest {

    private static final String BIG_ID = "9007199254740993";
    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-11-30T00:00:00Z");

    private final ObjectMapper objectMapper = new ObjectMapper();

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void shouldListServersWithStringIdsAndSecretExistenceOnly() throws Exception {
        McpServerService serverService = Mockito.mock(McpServerService.class);
        McpToolSyncService syncService = Mockito.mock(McpToolSyncService.class);
        McpToolGovernanceService governanceService = Mockito.mock(McpToolGovernanceService.class);
        AuthenticatedUser currentUser = authenticate("ADMIN");
        when(serverService.list(eq(currentUser), any(PageRequest.class), eq("ACTIVE"), eq("demo")))
                .thenReturn(PageResult.of(List.of(serverView()), 1, 20, 1));

        mockMvc(serverService, syncService, governanceService)
                .perform(get("/api/v1/mcp-servers")
                        .param("page", "1")
                        .param("pageSize", "20")
                        .param("status", "ACTIVE")
                        .param("keyword", "demo"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.message").value("MCP servers retrieved"))
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].id").value(BIG_ID))
                .andExpect(jsonPath("$.data.items[0].serverCode").value("demo"))
                .andExpect(jsonPath("$.data.items[0].hasSecretRef").value(true))
                .andExpect(jsonPath("$.data.items[0].secretRef").doesNotExist())
                .andExpect(jsonPath("$.data.items[0].lastSyncedAt").value("2026-11-30T00:00:00Z"))
                .andExpect(jsonPath("$.data.items[0].toolCounts.total").value(2))
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.page").value(1))
                .andExpect(jsonPath("$.data.pageSize").value(20))
                .andExpect(jsonPath("$.data.hasNext").value(false));

        verify(serverService).list(eq(currentUser), any(PageRequest.class), eq("ACTIVE"), eq("demo"));
    }

    @Test
    void shouldRegisterAServerWith201AndNeverEchoTheSecretReference() throws Exception {
        McpServerService serverService = Mockito.mock(McpServerService.class);
        McpToolSyncService syncService = Mockito.mock(McpToolSyncService.class);
        McpToolGovernanceService governanceService = Mockito.mock(McpToolGovernanceService.class);
        AuthenticatedUser currentUser = authenticate("ADMIN");
        when(serverService.register(eq(currentUser), any(CreateMcpServerRequest.class)))
                .thenReturn(serverView());

        mockMvc(serverService, syncService, governanceService)
                .perform(post("/api/v1/mcp-servers")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "serverCode":"demo",
                                  "name":"Demo server",
                                  "description":"Local demo",
                                  "transportType":"STREAMABLE_HTTP",
                                  "endpointUrl":"https://mcp.example.com/mcp",
                                  "authType":"BEARER_TOKEN",
                                  "secretRef":"agentflow.mcp.secrets.demo",
                                  "timeoutMs":5000,
                                  "maxTools":32
                                }
                                """))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.code").value("OK"))
                .andExpect(jsonPath("$.message").value("MCP server registered"))
                .andExpect(jsonPath("$.data.id").value(BIG_ID))
                .andExpect(jsonPath("$.data.hasSecretRef").value(true))
                .andExpect(jsonPath("$.data.secretRef").doesNotExist())
                .andExpect(jsonPath("$.data.authHeaderName").doesNotExist());

        ArgumentCaptor<CreateMcpServerRequest> captor = ArgumentCaptor.forClass(
                CreateMcpServerRequest.class
        );
        verify(serverService).register(eq(currentUser), captor.capture());
        org.assertj.core.api.Assertions.assertThat(captor.getValue().secretRef())
                .isEqualTo("agentflow.mcp.secrets.demo");
    }

    @Test
    void shouldGetOneServerByStringPathId() throws Exception {
        McpServerService serverService = Mockito.mock(McpServerService.class);
        McpToolSyncService syncService = Mockito.mock(McpToolSyncService.class);
        McpToolGovernanceService governanceService = Mockito.mock(McpToolGovernanceService.class);
        AuthenticatedUser currentUser = authenticate("ADMIN");
        when(serverService.getById(currentUser, 9007199254740993L)).thenReturn(serverView());

        mockMvc(serverService, syncService, governanceService)
                .perform(get("/api/v1/mcp-servers/{serverId}", BIG_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("MCP server retrieved"))
                .andExpect(jsonPath("$.data.id").value(BIG_ID));

        verify(serverService).getById(currentUser, 9007199254740993L);
    }

    @Test
    void shouldUpdateOneServer() throws Exception {
        McpServerService serverService = Mockito.mock(McpServerService.class);
        McpToolSyncService syncService = Mockito.mock(McpToolSyncService.class);
        McpToolGovernanceService governanceService = Mockito.mock(McpToolGovernanceService.class);
        AuthenticatedUser currentUser = authenticate("ADMIN");
        when(serverService.update(eq(currentUser), eq(9007199254740993L), any(UpdateMcpServerRequest.class)))
                .thenReturn(serverView());

        mockMvc(serverService, syncService, governanceService)
                .perform(put("/api/v1/mcp-servers/{serverId}", BIG_ID)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"name":"Renamed server","timeoutMs":7000}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("MCP server updated"))
                .andExpect(jsonPath("$.data.id").value(BIG_ID));

        verify(serverService).update(
                eq(currentUser),
                eq(9007199254740993L),
                any(UpdateMcpServerRequest.class)
        );
    }

    @Test
    void shouldEnableAndDisableAServer() throws Exception {
        McpServerService serverService = Mockito.mock(McpServerService.class);
        McpToolSyncService syncService = Mockito.mock(McpToolSyncService.class);
        McpToolGovernanceService governanceService = Mockito.mock(McpToolGovernanceService.class);
        AuthenticatedUser currentUser = authenticate("ADMIN");
        when(serverService.enable(currentUser, 9007199254740993L)).thenReturn(serverView());
        when(serverService.disable(currentUser, 9007199254740993L)).thenReturn(serverView("DISABLED"));

        MockMvc mockMvc = mockMvc(serverService, syncService, governanceService);

        mockMvc.perform(post("/api/v1/mcp-servers/{serverId}/enable", BIG_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("MCP server enabled"))
                .andExpect(jsonPath("$.data.id").value(BIG_ID));

        mockMvc.perform(post("/api/v1/mcp-servers/{serverId}/disable", BIG_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("MCP server disabled"))
                .andExpect(jsonPath("$.data.status").value("DISABLED"));

        verify(serverService).enable(currentUser, 9007199254740993L);
        verify(serverService).disable(currentUser, 9007199254740993L);
    }

    @Test
    void shouldSynchronizeAServer() throws Exception {
        McpServerService serverService = Mockito.mock(McpServerService.class);
        McpToolSyncService syncService = Mockito.mock(McpToolSyncService.class);
        McpToolGovernanceService governanceService = Mockito.mock(McpToolGovernanceService.class);
        AuthenticatedUser currentUser = authenticate("ADMIN");
        when(syncService.sync(currentUser, 9007199254740993L)).thenReturn(syncResult());

        mockMvc(serverService, syncService, governanceService)
                .perform(post("/api/v1/mcp-servers/{serverId}/sync", BIG_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("MCP server synchronized"))
                .andExpect(jsonPath("$.data.syncedAt").value("2026-11-30T00:00:00Z"))
                .andExpect(jsonPath("$.data.syncStatus").value("PARTIAL"))
                .andExpect(jsonPath("$.data.discoveredCount").value(2))
                .andExpect(jsonPath("$.data.createdCount").value(1))
                .andExpect(jsonPath("$.data.skippedCount").value(1))
                .andExpect(jsonPath("$.data.items[0].action").value("SKIPPED"))
                .andExpect(jsonPath("$.data.items[0].toolId").value("20"))
                .andExpect(jsonPath("$.data.items[0].toolCode").value("mcp__demo__write_tool"));

        verify(syncService).sync(currentUser, 9007199254740993L);
    }

    @Test
    void shouldListTheToolsMappedFromOneServer() throws Exception {
        McpServerService serverService = Mockito.mock(McpServerService.class);
        McpToolSyncService syncService = Mockito.mock(McpToolSyncService.class);
        McpToolGovernanceService governanceService = Mockito.mock(McpToolGovernanceService.class);
        AuthenticatedUser currentUser = authenticate("ADMIN");
        when(governanceService.listServerTools(currentUser, 9007199254740993L))
                .thenReturn(List.of(toolView()));

        mockMvc(serverService, syncService, governanceService)
                .perform(get("/api/v1/mcp-servers/{serverId}/tools", BIG_ID))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("MCP server tools retrieved"))
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].id").value("20"))
                .andExpect(jsonPath("$.data[0].mcpServerId").value(BIG_ID))
                .andExpect(jsonPath("$.data[0].type").value("MCP"))
                .andExpect(jsonPath("$.data[0].remoteToolName").value("payment_channel_status_query"))
                .andExpect(jsonPath("$.data[0].inputSchema.type").value("object"))
                .andExpect(jsonPath("$.data[0].config").doesNotExist());

        verify(governanceService).listServerTools(currentUser, 9007199254740993L);
    }

    @Test
    void shouldMapNonAdminAccessDeniedTo403() throws Exception {
        McpServerService serverService = Mockito.mock(McpServerService.class);
        McpToolSyncService syncService = Mockito.mock(McpToolSyncService.class);
        McpToolGovernanceService governanceService = Mockito.mock(McpToolGovernanceService.class);
        AuthenticatedUser currentUser = authenticate("USER");
        when(serverService.list(eq(currentUser), any(PageRequest.class), any(), any()))
                .thenThrow(new BusinessException(ErrorCode.AUTH_ACCESS_DENIED));

        mockMvc(serverService, syncService, governanceService)
                .perform(get("/api/v1/mcp-servers"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("AUTH_ACCESS_DENIED"));

        verify(serverService).list(eq(currentUser), any(PageRequest.class), any(), any());
    }

    @Test
    void shouldMapAnUnsafeEndpointTo400() throws Exception {
        McpServerService serverService = Mockito.mock(McpServerService.class);
        McpToolSyncService syncService = Mockito.mock(McpToolSyncService.class);
        McpToolGovernanceService governanceService = Mockito.mock(McpToolGovernanceService.class);
        authenticate("ADMIN");
        when(serverService.register(any(), any()))
                .thenThrow(new BusinessException(ErrorCode.MCP_ENDPOINT_NOT_ALLOWED));

        mockMvc(serverService, syncService, governanceService)
                .perform(post("/api/v1/mcp-servers")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"serverCode":"demo","name":"Demo","transportType":"STREAMABLE_HTTP",
                                 "endpointUrl":"http://169.254.169.254/latest/meta-data"}
                                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("MCP_ENDPOINT_NOT_ALLOWED"));
    }

    @Test
    void shouldMapADuplicateServerCodeTo409() throws Exception {
        McpServerService serverService = Mockito.mock(McpServerService.class);
        McpToolSyncService syncService = Mockito.mock(McpToolSyncService.class);
        McpToolGovernanceService governanceService = Mockito.mock(McpToolGovernanceService.class);
        authenticate("ADMIN");
        when(serverService.register(any(), any()))
                .thenThrow(new BusinessException(ErrorCode.MCP_SERVER_CODE_ALREADY_EXISTS));

        mockMvc(serverService, syncService, governanceService)
                .perform(post("/api/v1/mcp-servers")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"serverCode":"demo","name":"Demo","transportType":"STREAMABLE_HTTP",
                                 "endpointUrl":"https://mcp.example.com/mcp"}
                                """))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("MCP_SERVER_CODE_ALREADY_EXISTS"));
    }

    @Test
    void shouldMapAMissingServerTo404() throws Exception {
        McpServerService serverService = Mockito.mock(McpServerService.class);
        McpToolSyncService syncService = Mockito.mock(McpToolSyncService.class);
        McpToolGovernanceService governanceService = Mockito.mock(McpToolGovernanceService.class);
        authenticate("ADMIN");
        when(serverService.getById(any(), eq(9007199254740993L)))
                .thenThrow(new BusinessException(ErrorCode.MCP_SERVER_NOT_FOUND));

        mockMvc(serverService, syncService, governanceService)
                .perform(get("/api/v1/mcp-servers/{serverId}", BIG_ID))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("MCP_SERVER_NOT_FOUND"));
    }

    @Test
    void shouldRejectMalformedJsonBeforeCallingTheService() throws Exception {
        McpServerService serverService = Mockito.mock(McpServerService.class);
        McpToolSyncService syncService = Mockito.mock(McpToolSyncService.class);
        McpToolGovernanceService governanceService = Mockito.mock(McpToolGovernanceService.class);
        authenticate("ADMIN");

        mockMvc(serverService, syncService, governanceService)
                .perform(post("/api/v1/mcp-servers")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"serverCode\":"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("COMMON_REQUEST_BODY_INVALID"));

        verifyNoInteractions(serverService, syncService, governanceService);
    }

    private MockMvc mockMvc(
            McpServerService serverService,
            McpToolSyncService syncService,
            McpToolGovernanceService governanceService
    ) {
        ObjectMapper mvcObjectMapper = new ObjectMapper().findAndRegisterModules()
                .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
        return MockMvcBuilders.standaloneSetup(new McpServerController(
                        serverService,
                        syncService,
                        governanceService
                ))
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

    private static McpServerView serverView() {
        return serverView("ACTIVE");
    }

    private static McpServerView serverView(String status) {
        return new McpServerView(
                BIG_ID,
                "demo",
                "Demo server",
                "Local demo",
                "STREAMABLE_HTTP",
                "https://mcp.example.com/mcp",
                "BEARER_TOKEN",
                null,
                true,
                5000,
                32,
                status,
                NOW,
                "PARTIAL",
                null,
                NOW,
                NOW,
                new McpToolCountsView(2, 1, 1, 0, 0)
        );
    }

    private static McpSyncResult syncResult() {
        return new McpSyncResult(
                NOW,
                "PARTIAL",
                2,
                1,
                0,
                0,
                0,
                1,
                0,
                List.of(new McpSyncItemView(
                        "write_tool",
                        "20",
                        "mcp__demo__write_tool",
                        "SKIPPED",
                        null,
                        false,
                        false,
                        "Only read-only MCP tools are allowed"
                ))
        );
    }

    private McpToolView toolView() {
        try {
            return new McpToolView(
                    "20",
                    BIG_ID,
                    "mcp__demo__payment_channel_status_query",
                    "Payment channel status",
                    "Returns channel health",
                    "MCP",
                    "payment_channel_status_query",
                    "DISABLED",
                    true,
                    false,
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
