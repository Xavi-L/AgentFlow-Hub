package com.agentflow.mcp.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.agentflow.common.api.PageRequest;
import com.agentflow.common.api.PageResult;
import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.infra.mcp.McpEndpointValidator;
import com.agentflow.infra.mcp.McpSecretResolver;
import com.agentflow.mcp.dto.CreateMcpServerRequest;
import com.agentflow.mcp.dto.McpServerView;
import com.agentflow.mcp.dto.McpToolCountsView;
import com.agentflow.mcp.dto.UpdateMcpServerRequest;
import com.agentflow.mcp.model.McpServer;
import com.agentflow.mcp.model.McpToolCountsRow;
import com.agentflow.mcp.repository.McpServerMapper;
import com.agentflow.user.security.AuthenticatedUser;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DuplicateKeyException;

@ExtendWith(MockitoExtension.class)
class McpServerServiceTest {

    private static final Clock CLOCK =
            Clock.fixed(Instant.parse("2026-11-30T00:00:00Z"), ZoneOffset.UTC);

    @Mock
    private McpServerMapper mcpServerMapper;

    @Mock
    private McpSecretResolver secretResolver;

    @Mock
    private McpEndpointValidator endpointValidator;

    @Captor
    private ArgumentCaptor<McpServer> serverCaptor;

    private McpServerService service;

    @BeforeEach
    void setUp() {
        service = new McpServerService(
                mcpServerMapper,
                secretResolver,
                endpointValidator,
                new McpViewMapper(new ObjectMapper()),
                CLOCK
        );
    }

    @Test
    void shouldRegisterAStreamableHttpServerWithSafeDefaults() {
        when(endpointValidator.validate("https://mcp.example.com/mcp"))
                .thenReturn(URI.create("https://mcp.example.com/mcp"));
        when(mcpServerMapper.selectVisibleByServerCode("demo")).thenReturn(null);

        McpServerView view = service.register(admin(), request(
                "demo", "Demo server", null, "STREAMABLE_HTTP",
                "https://mcp.example.com/mcp", null, null, null, null, null
        ));

        verify(mcpServerMapper).insertServer(serverCaptor.capture());
        McpServer saved = serverCaptor.getValue();
        assertThat(saved.getServerCode()).isEqualTo("demo");
        assertThat(saved.getName()).isEqualTo("Demo server");
        assertThat(saved.getDescription()).isEmpty();
        assertThat(saved.getTransportType()).isEqualTo("STREAMABLE_HTTP");
        assertThat(saved.getEndpointUrl()).isEqualTo("https://mcp.example.com/mcp");
        assertThat(saved.getAuthType()).isEqualTo("NONE");
        assertThat(saved.getAuthHeaderName()).isNull();
        assertThat(saved.getSecretRef()).isNull();
        assertThat(saved.getTimeoutMs()).isEqualTo(5000);
        assertThat(saved.getMaxTools()).isEqualTo(32);
        assertThat(saved.getStatus()).isEqualTo("ACTIVE");
        assertThat(saved.getCreatedAt()).isEqualTo(OffsetDateTime.now(CLOCK));
        assertThat(saved.getUpdatedAt()).isEqualTo(OffsetDateTime.now(CLOCK));

        assertThat(view.id()).isEqualTo(String.valueOf(saved.getId()));
        assertThat(view.hasSecretRef()).isFalse();
        assertThat(view.authHeaderName()).isNull();
        assertThat(view.toolCounts()).isEqualTo(McpToolCountsView.empty());
    }

    @Test
    void shouldRejectANonAdminCallerBeforeTouchingPersistence() {
        assertThatThrownBy(() -> service.register(
                new AuthenticatedUser(2L, "user", "User", "USER"),
                request("demo", "Demo", null, "STREAMABLE_HTTP", "https://mcp.example.com", null, null, null, null, null)
        ))
                .isInstanceOfSatisfying(BusinessException.class, ex ->
                        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.AUTH_ACCESS_DENIED));

        verify(mcpServerMapper, never()).insertServer(any());
    }

    @Test
    void shouldRejectServerCodeThatBreaksTheFormatContract() {
        assertInvalidCode("DemoServer");
        assertInvalidCode("demo__server");
        assertInvalidCode("1demo");
        assertInvalidCode("demo.server");
    }

    @Test
    void shouldRejectAnyTransportOtherThanStreamableHttp() {
        assertThatThrownBy(() -> service.register(admin(), request(
                "demo", "Demo", null, "STDIO", "https://mcp.example.com", null, null, null, null, null
        )))
                .isInstanceOfSatisfying(BusinessException.class, ex ->
                        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.COMMON_PARAM_INVALID));
    }

    @Test
    void shouldRejectABearerTokenWithoutASecretReference() {
        assertThatThrownBy(() -> service.register(admin(), request(
                "demo", "Demo", null, "STREAMABLE_HTTP", "https://mcp.example.com",
                "BEARER_TOKEN", null, null, null, null
        )))
                .isInstanceOfSatisfying(BusinessException.class, ex ->
                        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.COMMON_PARAM_INVALID));
        verify(secretResolver, never()).requireConfigured(any());
    }

    @Test
    void shouldRejectForbiddenApiKeyHeaderNames() {
        assertThatThrownBy(() -> service.register(admin(), request(
                "demo", "Demo", null, "STREAMABLE_HTTP", "https://mcp.example.com",
                "API_KEY_HEADER", "Authorization", "agentflow.mcp.secrets.demo", null, null
        )))
                .isInstanceOfSatisfying(BusinessException.class, ex ->
                        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.COMMON_PARAM_INVALID));
        verify(secretResolver, never()).requireConfigured(any());
    }

    @Test
    void shouldRejectADuplicateServerCodeFoundDuringPreCheck() {
        when(endpointValidator.validate(any())).thenReturn(URI.create("https://mcp.example.com"));
        when(mcpServerMapper.selectVisibleByServerCode("demo")).thenReturn(new McpServer());

        assertThatThrownBy(() -> service.register(admin(), request(
                "demo", "Demo", null, "STREAMABLE_HTTP", "https://mcp.example.com", null, null, null, null, null
        )))
                .isInstanceOfSatisfying(BusinessException.class, ex ->
                        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.MCP_SERVER_CODE_ALREADY_EXISTS));
        verify(mcpServerMapper, never()).insertServer(any());
    }

    @Test
    void shouldMapADuplicateKeyRaceToTheSameStableError() {
        when(endpointValidator.validate(any())).thenReturn(URI.create("https://mcp.example.com"));
        when(mcpServerMapper.selectVisibleByServerCode("demo")).thenReturn(null);
        when(mcpServerMapper.insertServer(any())).thenThrow(new DuplicateKeyException("duplicate"));

        assertThatThrownBy(() -> service.register(admin(), request(
                "demo", "Demo", null, "STREAMABLE_HTTP", "https://mcp.example.com", null, null, null, null, null
        )))
                .isInstanceOfSatisfying(BusinessException.class, ex ->
                        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.MCP_SERVER_CODE_ALREADY_EXISTS));
    }

    @Test
    void shouldListServersWithTheirAggregatedToolCounts() {
        McpServer server = server(10L, "demo", "ACTIVE");
        when(mcpServerMapper.countVisible("ACTIVE", "demo")).thenReturn(1L);
        when(mcpServerMapper.selectPageVisible("ACTIVE", "demo", 20, 0)).thenReturn(List.of(server));
        McpToolCountsRow counts = new McpToolCountsRow();
        counts.setMcpServerId(10L);
        counts.setTotal(3);
        counts.setActive(1);
        counts.setDisabled(2);
        counts.setDrifted(1);
        counts.setMissing(1);
        when(mcpServerMapper.selectToolCountsByServerIds(List.of(10L))).thenReturn(List.of(counts));

        PageResult<McpServerView> page = service.list(
                admin(),
                new PageRequest(1, 20),
                " active ",
                " demo "
        );

        assertThat(page.getTotal()).isEqualTo(1);
        assertThat(page.getItems()).hasSize(1);
        assertThat(page.getItems().get(0).toolCounts())
                .isEqualTo(new McpToolCountsView(3, 1, 2, 1, 1));
    }

    @Test
    void shouldRejectAnUnknownStatusFilter() {
        assertThatThrownBy(() -> service.list(admin(), new PageRequest(1, 20), "ARCHIVED", null))
                .isInstanceOfSatisfying(BusinessException.class, ex ->
                        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.COMMON_PARAM_INVALID));
    }

    @Test
    void shouldReturnNotFoundForAMissingServer() {
        when(mcpServerMapper.selectVisibleById(99L)).thenReturn(null);

        assertThatThrownBy(() -> service.getById(admin(), 99L))
                .isInstanceOfSatisfying(BusinessException.class, ex ->
                        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.MCP_SERVER_NOT_FOUND));
    }

    @Test
    void shouldRejectAnInPlaceServerCodeChange() {
        when(mcpServerMapper.selectVisibleByIdForUpdate(10L))
                .thenReturn(server(10L, "demo", "ACTIVE"));

        assertThatThrownBy(() -> service.update(admin(), 10L, new UpdateMcpServerRequest(
                "renamed", null, null, null, null, null, null, null, null, null
        )))
                .isInstanceOfSatisfying(BusinessException.class, ex ->
                        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.MCP_SERVER_CODE_IMMUTABLE));
        verify(mcpServerMapper, never()).updateConfig(any());
    }

    @Test
    void shouldEnableAndDisableIdempotently() {
        McpServer server = server(10L, "demo", "DISABLED");
        when(mcpServerMapper.selectVisibleByIdForUpdate(10L)).thenReturn(server);
        when(mcpServerMapper.selectToolCountsByServerIds(List.of(10L))).thenReturn(List.of());

        McpServerView enabled = service.enable(admin(), 10L);
        verify(mcpServerMapper).updateStatus(10L, "ACTIVE", OffsetDateTime.now(CLOCK));
        assertThat(enabled.status()).isEqualTo("ACTIVE");

        McpServer disabledServer = server(10L, "demo", "ACTIVE");
        when(mcpServerMapper.selectVisibleByIdForUpdate(10L)).thenReturn(disabledServer);
        McpServerView disabled = service.disable(admin(), 10L);
        verify(mcpServerMapper).updateStatus(10L, "DISABLED", OffsetDateTime.now(CLOCK));
        assertThat(disabled.status()).isEqualTo("DISABLED");
    }

    private void assertInvalidCode(String serverCode) {
        assertThatThrownBy(() -> service.register(admin(), request(
                serverCode, "Demo", null, "STREAMABLE_HTTP", "https://mcp.example.com", null, null, null, null, null
        )))
                .isInstanceOfSatisfying(BusinessException.class, ex ->
                        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.COMMON_PARAM_INVALID));
        verify(mcpServerMapper, never()).insertServer(any());
    }

    private static AuthenticatedUser admin() {
        return new AuthenticatedUser(1L, "admin", "Admin", "ADMIN");
    }

    private static CreateMcpServerRequest request(
            String serverCode,
            String name,
            String description,
            String transportType,
            String endpointUrl,
            String authType,
            String authHeaderName,
            String secretRef,
            Integer timeoutMs,
            Integer maxTools
    ) {
        return new CreateMcpServerRequest(
                serverCode,
                name,
                description,
                transportType,
                endpointUrl,
                authType,
                authHeaderName,
                secretRef,
                timeoutMs,
                maxTools
        );
    }

    private static McpServer server(Long id, String serverCode, String status) {
        McpServer server = new McpServer();
        server.setId(id);
        server.setServerCode(serverCode);
        server.setName("Demo server");
        server.setDescription("");
        server.setTransportType("STREAMABLE_HTTP");
        server.setEndpointUrl("https://mcp.example.com/mcp");
        server.setAuthType("NONE");
        server.setTimeoutMs(5000);
        server.setMaxTools(32);
        server.setStatus(status);
        server.setCreatedAt(OffsetDateTime.now(CLOCK));
        server.setUpdatedAt(OffsetDateTime.now(CLOCK));
        return server;
    }
}
