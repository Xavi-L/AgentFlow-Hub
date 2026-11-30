package com.agentflow.mcp.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.mcp.dto.McpToolView;
import com.agentflow.mcp.model.McpServer;
import com.agentflow.mcp.model.McpToolDefinitionRow;
import com.agentflow.mcp.repository.McpServerMapper;
import com.agentflow.mcp.repository.McpToolDefinitionMapper;
import com.agentflow.tool.ToolSchemaFingerprint;
import com.agentflow.tool.adapter.mcp.McpToolSchemaValidator;
import com.agentflow.user.security.AuthenticatedUser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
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

@ExtendWith(MockitoExtension.class)
class McpToolGovernanceServiceTest {

    private static final Clock CLOCK =
            Clock.fixed(Instant.parse("2026-11-30T00:00:00Z"), ZoneOffset.UTC);

    @Mock
    private McpToolDefinitionMapper mcpToolDefinitionMapper;

    @Mock
    private McpServerMapper mcpServerMapper;

    @Captor
    private ArgumentCaptor<String> descriptionCaptor;

    @Captor
    private ArgumentCaptor<String> inputSchemaCaptor;

    @Captor
    private ArgumentCaptor<String> configCaptor;

    @Captor
    private ArgumentCaptor<String> statusCaptor;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private McpToolGovernanceService service;

    @BeforeEach
    void setUp() {
        service = new McpToolGovernanceService(
                mcpToolDefinitionMapper,
                mcpServerMapper,
                new McpToolSchemaValidator(),
                new McpViewMapper(objectMapper),
                objectMapper,
                CLOCK
        );
    }

    @Test
    void shouldRejectANonAdminCaller() {
        assertThatThrownBy(() -> service.enableMcpTool(user(), 20L))
                .isInstanceOfSatisfying(BusinessException.class, ex ->
                        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.AUTH_ACCESS_DENIED));
        verify(mcpToolDefinitionMapper, never()).selectVisibleByIdForUpdate(any());
    }

    @Test
    void shouldRejectNonMcpToolsForEveryReviewAction() {
        McpToolDefinitionRow builtin = row("BUILTIN", "ACTIVE", validSchema(), baseConfig(validSchema()));
        when(mcpToolDefinitionMapper.selectVisibleByIdForUpdate(20L)).thenReturn(builtin);

        assertCode(() -> service.enableMcpTool(admin(), 20L), ErrorCode.MCP_TOOL_NOT_MCP);
        assertCode(() -> service.disableMcpTool(admin(), 20L), ErrorCode.MCP_TOOL_NOT_MCP);
        assertCode(() -> service.acceptDrift(admin(), 20L), ErrorCode.MCP_TOOL_NOT_MCP);
    }

    @Test
    void shouldEnableAReadonlyMcpToolWhoseServerIsActive() {
        JsonNode schema = validSchema();
        McpToolDefinitionRow row = row("MCP", "DISABLED", schema, baseConfig(schema));
        when(mcpToolDefinitionMapper.selectVisibleByIdForUpdate(20L)).thenReturn(row);
        when(mcpServerMapper.selectVisibleById(10L)).thenReturn(server("ACTIVE"));

        McpToolView view = service.enableMcpTool(admin(), 20L);

        assertThat(view.status()).isEqualTo("ACTIVE");
        assertThat(view.readonly()).isTrue();
        verify(mcpToolDefinitionMapper).updateMcpToolStatus(
                20L,
                "ACTIVE",
                OffsetDateTime.now(CLOCK)
        );
    }

    @Test
    void shouldRejectEnableWhenTheServerIsMissingOrDisabled() {
        JsonNode schema = validSchema();
        McpToolDefinitionRow row = row("MCP", "DISABLED", schema, baseConfig(schema));
        when(mcpToolDefinitionMapper.selectVisibleByIdForUpdate(20L)).thenReturn(row);
        when(mcpServerMapper.selectVisibleById(10L)).thenReturn(null);
        assertCode(() -> service.enableMcpTool(admin(), 20L), ErrorCode.MCP_SERVER_NOT_FOUND);

        when(mcpServerMapper.selectVisibleById(10L)).thenReturn(server("DISABLED"));
        assertCode(() -> service.enableMcpTool(admin(), 20L), ErrorCode.MCP_SERVER_DISABLED);
    }

    @Test
    void shouldRejectEnableWhenTheSchemaHasDrifted() {
        JsonNode schema = validSchema();
        ObjectNode config = baseConfig(schema);
        config.put("schemaDrifted", true);
        McpToolDefinitionRow row = row("MCP", "DISABLED", schema, config);
        when(mcpToolDefinitionMapper.selectVisibleByIdForUpdate(20L)).thenReturn(row);
        when(mcpServerMapper.selectVisibleById(10L)).thenReturn(server("ACTIVE"));

        assertCode(() -> service.enableMcpTool(admin(), 20L), ErrorCode.MCP_TOOL_SCHEMA_DRIFT);
    }

    @Test
    void shouldRejectEnableWhenTheToolIsNotReadonly() {
        JsonNode schema = validSchema();
        ObjectNode config = baseConfig(schema);
        config.put("readonly", false);
        McpToolDefinitionRow row = row("MCP", "DISABLED", schema, config);
        when(mcpToolDefinitionMapper.selectVisibleByIdForUpdate(20L)).thenReturn(row);
        when(mcpServerMapper.selectVisibleById(10L)).thenReturn(server("ACTIVE"));

        assertCode(() -> service.enableMcpTool(admin(), 20L), ErrorCode.MCP_TOOL_NOT_ENABLEABLE);
    }

    @Test
    void shouldRejectEnableWhenRetryOrConfirmationIsSet() {
        JsonNode schema = validSchema();
        McpToolDefinitionRow row = row("MCP", "DISABLED", schema, baseConfig(schema));
        row.setRetryCount(2);
        when(mcpToolDefinitionMapper.selectVisibleByIdForUpdate(20L)).thenReturn(row);
        when(mcpServerMapper.selectVisibleById(10L)).thenReturn(server("ACTIVE"));

        assertCode(() -> service.enableMcpTool(admin(), 20L), ErrorCode.MCP_TOOL_NOT_ENABLEABLE);
    }

    @Test
    void shouldRejectEnableWhenTheStoredSchemaIsUnsupported() {
        JsonNode unsupported = unsupportedSchema();
        McpToolDefinitionRow row = row("MCP", "DISABLED", unsupported, baseConfig(validSchema()));
        when(mcpToolDefinitionMapper.selectVisibleByIdForUpdate(20L)).thenReturn(row);
        when(mcpServerMapper.selectVisibleById(10L)).thenReturn(server("ACTIVE"));

        assertCode(() -> service.enableMcpTool(admin(), 20L), ErrorCode.MCP_TOOL_SCHEMA_UNSUPPORTED);
    }

    @Test
    void shouldDisableAToolEvenWhenItsServerIsDisabled() {
        JsonNode schema = validSchema();
        McpToolDefinitionRow row = row("MCP", "ACTIVE", schema, baseConfig(schema));
        when(mcpToolDefinitionMapper.selectVisibleByIdForUpdate(20L)).thenReturn(row);

        McpToolView view = service.disableMcpTool(admin(), 20L);

        assertThat(view.status()).isEqualTo("DISABLED");
        verify(mcpToolDefinitionMapper).updateMcpToolStatus(
                20L,
                "DISABLED",
                OffsetDateTime.now(CLOCK)
        );
        verify(mcpServerMapper, never()).selectVisibleById(any());
    }

    @Test
    void shouldAcceptDriftAndKeepTheToolDisabledWithTheNewImplementationVersion() throws Exception {
        JsonNode newSchema = validSchema();
        String newSchemaHash = ToolSchemaFingerprint.sha256(newSchema);
        ObjectNode config = baseConfig(newSchema);
        config.put("schemaDrifted", true);
        config.set("pendingRemoteSchema", newSchema.deepCopy());
        config.put("pendingRemoteSchemaHash", newSchemaHash);
        config.put("pendingRemoteDescription", "New description");
        config.put("pendingRemoteDescriptionHash", "description-hash");
        McpToolDefinitionRow row = row("MCP", "DISABLED", newSchema, config);
        when(mcpToolDefinitionMapper.selectVisibleByIdForUpdate(20L)).thenReturn(row);

        McpToolView view = service.acceptDrift(admin(), 20L);

        assertThat(view.status()).isEqualTo("DISABLED");
        verify(mcpToolDefinitionMapper).updateMcpToolAcceptDrift(
                eq(20L),
                descriptionCaptor.capture(),
                inputSchemaCaptor.capture(),
                configCaptor.capture(),
                statusCaptor.capture(),
                eq(OffsetDateTime.now(CLOCK))
        );
        assertThat(descriptionCaptor.getValue()).isEqualTo("New description");
        assertThat(inputSchemaCaptor.getValue()).isEqualTo(newSchema.toString());
        assertThat(statusCaptor.getValue()).isEqualTo("DISABLED");

        JsonNode persisted = objectMapper.readTree(configCaptor.getValue());
        assertThat(persisted.path("schemaDrifted").asBoolean()).isFalse();
        assertThat(persisted.path("remoteSchemaHash").asText()).isEqualTo(newSchemaHash);
        assertThat(persisted.path("remoteDescriptionHash").asText()).isEqualTo("description-hash");
        assertThat(persisted.path("implementationVersion").asText())
                .isEqualTo("mcp-v1:" + newSchemaHash.substring(0, 12));
        assertThat(persisted.get("pendingRemoteSchema").isNull()).isTrue();
        assertThat(persisted.get("pendingRemoteSchemaHash").isNull()).isTrue();
        assertThat(persisted.get("pendingRemoteDescription").isNull()).isTrue();
        assertThat(persisted.get("pendingRemoteDescriptionHash").isNull()).isTrue();
    }

    @Test
    void shouldKeepRemoteMissingWhenAcceptingDriftSoTheToolCannotBeEnabled() throws Exception {
        JsonNode newSchema = validSchema();
        String newSchemaHash = ToolSchemaFingerprint.sha256(newSchema);
        ObjectNode config = baseConfig(newSchema);
        config.put("schemaDrifted", true);
        config.put("remoteMissing", true);
        config.set("pendingRemoteSchema", newSchema.deepCopy());
        config.put("pendingRemoteSchemaHash", newSchemaHash);
        config.put("pendingRemoteDescription", "New description");
        config.put("pendingRemoteDescriptionHash", "description-hash");
        McpToolDefinitionRow row = row("MCP", "DISABLED", newSchema, config);
        when(mcpToolDefinitionMapper.selectVisibleByIdForUpdate(20L)).thenReturn(row);

        service.acceptDrift(admin(), 20L);

        verify(mcpToolDefinitionMapper).updateMcpToolAcceptDrift(
                eq(20L),
                descriptionCaptor.capture(),
                inputSchemaCaptor.capture(),
                configCaptor.capture(),
                statusCaptor.capture(),
                eq(OffsetDateTime.now(CLOCK))
        );
        JsonNode persisted = objectMapper.readTree(configCaptor.getValue());
        assertThat(persisted.path("schemaDrifted").asBoolean()).isFalse();
        assertThat(persisted.path("remoteMissing").asBoolean())
                .as("a missing tool must stay missing until observed in a real sync")
                .isTrue();
        assertThat(persisted.get("pendingRemoteSchema").isNull()).isTrue();
        assertThat(statusCaptor.getValue()).isEqualTo("DISABLED");
    }

    @Test
    void shouldRejectAcceptDriftWhenNothingIsPending() {
        JsonNode schema = validSchema();
        McpToolDefinitionRow row = row("MCP", "DISABLED", schema, baseConfig(schema));
        when(mcpToolDefinitionMapper.selectVisibleByIdForUpdate(20L)).thenReturn(row);

        assertCode(() -> service.acceptDrift(admin(), 20L), ErrorCode.MCP_TOOL_NOT_DRIFTED);
    }

    @Test
    void shouldRejectAcceptDriftWhenThePendingSchemaIsUnsupported() {
        JsonNode unsupported = unsupportedSchema();
        ObjectNode config = baseConfig(validSchema());
        config.put("schemaDrifted", true);
        config.set("pendingRemoteSchema", unsupported.deepCopy());
        config.put("pendingRemoteSchemaHash", "hash");
        McpToolDefinitionRow row = row("MCP", "DISABLED", validSchema(), config);
        when(mcpToolDefinitionMapper.selectVisibleByIdForUpdate(20L)).thenReturn(row);

        assertCode(() -> service.acceptDrift(admin(), 20L), ErrorCode.MCP_TOOL_SCHEMA_UNSUPPORTED);
    }

    @Test
    void shouldListServerToolsAfterVerifyingTheServerExists() {
        JsonNode schema = validSchema();
        when(mcpServerMapper.selectVisibleById(10L)).thenReturn(server("ACTIVE"));
        when(mcpToolDefinitionMapper.selectVisibleByServerId(10L))
                .thenReturn(List.of(row("MCP", "DISABLED", schema, baseConfig(schema))));

        List<McpToolView> tools = service.listServerTools(admin(), 10L);

        assertThat(tools).hasSize(1);
        assertThat(tools.get(0).remoteToolName()).isEqualTo("payment_channel_status_query");
    }

    private void assertCode(org.assertj.core.api.ThrowableAssert.ThrowingCallable action, ErrorCode code) {
        assertThatThrownBy(action)
                .isInstanceOfSatisfying(BusinessException.class, ex ->
                        assertThat(ex.getErrorCode()).isEqualTo(code));
    }

    private ObjectNode baseConfig(JsonNode schema) {
        String schemaHash = ToolSchemaFingerprint.sha256(schema);
        ObjectNode config = objectMapper.createObjectNode();
        config.put("remoteToolName", "payment_channel_status_query");
        config.put("readonly", true);
        config.put("implementationVersion", "mcp-v1:" + schemaHash.substring(0, 12));
        config.put("remoteSchemaHash", schemaHash);
        config.put("remoteDescriptionHash", "description-hash");
        config.put("schemaDrifted", false);
        config.put("remoteMissing", false);
        config.put("lastSyncedAt", "2026-11-01T00:00:00Z");
        return config;
    }

    private McpToolDefinitionRow row(
            String type,
            String status,
            JsonNode inputSchema,
            ObjectNode config
    ) {
        McpToolDefinitionRow row = new McpToolDefinitionRow();
        row.setId(20L);
        row.setMcpServerId(10L);
        row.setToolCode("mcp__demo__payment_channel_status_query");
        row.setName("Payment channel status");
        row.setDescription("Returns channel health");
        row.setType(type);
        row.setInputSchemaJson(inputSchema.toString());
        row.setOutputSchemaJson("{}");
        row.setConfigJson(config.toString());
        row.setTimeoutMs(5000);
        row.setRetryCount(0);
        row.setRequiresConfirmation(false);
        row.setPermissionLevel("MEDIUM");
        row.setStatus(status);
        row.setCreatedAt(OffsetDateTime.now(CLOCK));
        row.setUpdatedAt(OffsetDateTime.now(CLOCK));
        return row;
    }

    private JsonNode validSchema() {
        try {
            return objectMapper.readTree("""
                    {"type":"object","properties":{"channelCode":{"type":"string","enum":["ALIPAY"]}},"required":["channelCode"],"additionalProperties":false}
                    """);
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private JsonNode unsupportedSchema() {
        try {
            return objectMapper.readTree("""
                    {"type":"object","properties":{"value":{"type":"number"}}}
                    """);
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static McpServer server(String status) {
        McpServer server = new McpServer();
        server.setId(10L);
        server.setServerCode("demo");
        server.setName("Demo server");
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

    private static AuthenticatedUser admin() {
        return new AuthenticatedUser(1L, "admin", "Admin", "ADMIN");
    }

    private static AuthenticatedUser user() {
        return new AuthenticatedUser(2L, "user", "User", "USER");
    }
}
