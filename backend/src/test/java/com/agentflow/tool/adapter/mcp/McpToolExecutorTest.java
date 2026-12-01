package com.agentflow.tool.adapter.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot.ToolSnapshot;
import com.agentflow.agent.trace.TracePayloadProperties;
import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.infra.mcp.McpEndpointAuth;
import com.agentflow.infra.mcp.McpProperties;
import com.agentflow.infra.mcp.McpSecretResolver;
import com.agentflow.infra.mcp.McpToolCallResponse;
import com.agentflow.infra.mcp.McpToolTimeoutException;
import com.agentflow.mcp.model.McpServer;
import com.agentflow.mcp.repository.McpServerMapper;
import com.agentflow.tool.BuiltinToolHandler;
import com.agentflow.tool.ToolDefinition;
import com.agentflow.tool.ToolSchemaFingerprint;
import com.agentflow.tool.ToolTaskExecutionException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class McpToolExecutorTest {

    private static final String ENDPOINT = "https://mcp.example.com/mcp";
    private static final String SERVER_CODE = "demo-mcp";
    private static final String REMOTE_TOOL = "payment_channel_status_query";
    private static final String IMPLEMENTATION_VERSION = "mcp-v1-abc";
    private static final String SCHEMA = """
            {"type":"object","properties":{"channel":{"type":"string","minLength":1,"maxLength":64}},
             "required":["channel"],"additionalProperties":false}
            """;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final McpToolSchemaValidator schemaValidator = new McpToolSchemaValidator();

    private McpServerMapper serverMapper;
    private McpToolCallClient callClient;
    private McpToolResultNormalizer normalizer;
    private McpSecretResolver secretResolver;
    private McpToolExecutor executor;

    @BeforeEach
    void setUp() {
        McpProperties properties = new McpProperties();
        properties.setSecrets(java.util.Map.of("token", "resolved-secret"));
        serverMapper = mock(McpServerMapper.class);
        callClient = mock(McpToolCallClient.class);
        normalizer = mock(McpToolResultNormalizer.class);
        secretResolver = new McpSecretResolver(properties, key -> null);
        executor = new McpToolExecutor(
                serverMapper,
                callClient,
                normalizer,
                schemaValidator,
                secretResolver
        );
    }

    @Test
    void shouldResolveTargetAndUseTheMinimumTimeout() throws Exception {
        JsonNode schema = objectMapper.readTree(SCHEMA);
        McpServer server = activeServer(4000);
        when(serverMapper.selectVisibleById(1L)).thenReturn(server);

        McpToolExecutor.McpExecutionTarget target = executor.validateAndResolveTarget(
                currentTool(schema, config(), 3000, 0, false, 1L),
                frozenTool(schema, ToolSchemaFingerprint.sha256(schema), IMPLEMENTATION_VERSION, 2000)
        );

        assertThat(target.server()).isSameAs(server);
        assertThat(target.remoteToolName()).isEqualTo(REMOTE_TOOL);
        assertThat(target.effectiveToolAndServerTimeoutMs()).isEqualTo(2000);
    }

    @Test
    void shouldRejectMissingServer() throws Exception {
        JsonNode schema = objectMapper.readTree(SCHEMA);
        when(serverMapper.selectVisibleById(1L)).thenReturn(null);

        assertBusinessError(
                currentTool(schema, config(), 3000, 0, false, 1L),
                frozenTool(schema, ToolSchemaFingerprint.sha256(schema), IMPLEMENTATION_VERSION, 2000),
                ErrorCode.MCP_SERVER_NOT_FOUND
        );
    }

    @Test
    void shouldRejectDisabledServer() throws Exception {
        JsonNode schema = objectMapper.readTree(SCHEMA);
        McpServer server = activeServer(4000);
        server.setStatus("DISABLED");
        when(serverMapper.selectVisibleById(1L)).thenReturn(server);

        assertBusinessError(
                currentTool(schema, config(), 3000, 0, false, 1L),
                frozenTool(schema, ToolSchemaFingerprint.sha256(schema), IMPLEMENTATION_VERSION, 2000),
                ErrorCode.MCP_SERVER_DISABLED
        );
    }

    @Test
    void shouldRejectSchemaDrift() throws Exception {
        JsonNode schema = objectMapper.readTree(SCHEMA);
        when(serverMapper.selectVisibleById(1L)).thenReturn(activeServer(4000));
        ObjectNode config = config();
        config.put("schemaDrifted", true);

        assertBusinessError(
                currentTool(schema, config, 3000, 0, false, 1L),
                frozenTool(schema, ToolSchemaFingerprint.sha256(schema), IMPLEMENTATION_VERSION, 2000),
                ErrorCode.MCP_TOOL_SCHEMA_DRIFT
        );
    }

    @Test
    void shouldRejectRemoteMissingDefinition() throws Exception {
        JsonNode schema = objectMapper.readTree(SCHEMA);
        when(serverMapper.selectVisibleById(1L)).thenReturn(activeServer(4000));
        ObjectNode config = config();
        config.put("remoteMissing", true);

        assertDefinitionChanged(
                currentTool(schema, config, 3000, 0, false, 1L),
                frozenTool(schema, ToolSchemaFingerprint.sha256(schema), IMPLEMENTATION_VERSION, 2000)
        );
    }

    @Test
    void shouldRejectNonReadonlyDefinition() throws Exception {
        JsonNode schema = objectMapper.readTree(SCHEMA);
        when(serverMapper.selectVisibleById(1L)).thenReturn(activeServer(4000));
        ObjectNode config = config();
        config.put("readonly", false);

        assertDefinitionChanged(
                currentTool(schema, config, 3000, 0, false, 1L),
                frozenTool(schema, ToolSchemaFingerprint.sha256(schema), IMPLEMENTATION_VERSION, 2000)
        );
    }

    @Test
    void shouldRejectDefinitionWithRetryOrConfirmation() throws Exception {
        JsonNode schema = objectMapper.readTree(SCHEMA);
        when(serverMapper.selectVisibleById(1L)).thenReturn(activeServer(4000));
        ToolSnapshot frozen =
                frozenTool(schema, ToolSchemaFingerprint.sha256(schema), IMPLEMENTATION_VERSION, 2000);

        assertDefinitionChanged(
                currentTool(schema, config(), 3000, 1, false, 1L),
                frozen
        );
        assertDefinitionChanged(
                currentTool(schema, config(), 3000, 0, true, 1L),
                frozen
        );
    }

    @Test
    void shouldRejectWrongServerIdentityOrCode() throws Exception {
        JsonNode schema = objectMapper.readTree(SCHEMA);
        when(serverMapper.selectVisibleById(1L)).thenReturn(activeServer(4000));
        String hash = ToolSchemaFingerprint.sha256(schema);

        assertDefinitionChanged(
                currentTool(schema, config(), 3000, 0, false, 1L),
                new ToolSnapshot(
                        "1",
                        REMOTE_TOOL,
                        "Payment channel status",
                        "description",
                        schema,
                        hash,
                        IMPLEMENTATION_VERSION,
                        2000,
                        "MCP",
                        "2",
                        SERVER_CODE
                )
        );
        assertDefinitionChanged(
                currentTool(schema, config(), 3000, 0, false, 1L),
                new ToolSnapshot(
                        "1",
                        REMOTE_TOOL,
                        "Payment channel status",
                        "description",
                        schema,
                        hash,
                        IMPLEMENTATION_VERSION,
                        2000,
                        "MCP",
                        "1",
                        "other-mcp"
                )
        );
    }

    @Test
    void shouldRejectWrongImplementationVersionOrSchemaHash() throws Exception {
        JsonNode schema = objectMapper.readTree(SCHEMA);
        when(serverMapper.selectVisibleById(1L)).thenReturn(activeServer(4000));
        String hash = ToolSchemaFingerprint.sha256(schema);

        assertDefinitionChanged(
                currentTool(schema, config(), 3000, 0, false, 1L),
                frozenTool(schema, hash, "other-version", 2000)
        );
        assertDefinitionChanged(
                currentTool(schema, config(), 3000, 0, false, 1L),
                frozenTool(schema, "deadbeef", IMPLEMENTATION_VERSION, 2000)
        );
    }

    @Test
    void shouldRejectUnsupportedSchema() throws Exception {
        JsonNode schema = objectMapper.readTree("""
                {"type":"object","properties":{"count":{"type":"number"}}}
                """);
        when(serverMapper.selectVisibleById(1L)).thenReturn(activeServer(4000));
        String hash = ToolSchemaFingerprint.sha256(schema);

        assertDefinitionChanged(
                currentTool(schema, config(), 3000, 0, false, 1L),
                frozenTool(schema, hash, IMPLEMENTATION_VERSION, 2000)
        );
    }

    @Test
    void shouldDelegateToCallClientAndNormalizerScrubbingEchoedSecret() throws Exception {
        McpToolResultNormalizer realNormalizer =
                new McpToolResultNormalizer(objectMapper, new TracePayloadProperties());
        McpToolExecutor realExecutor = new McpToolExecutor(
                serverMapper,
                callClient,
                realNormalizer,
                schemaValidator,
                secretResolver
        );
        McpServer server = activeServer(4000);
        ObjectNode structured = objectMapper.createObjectNode();
        structured.put("status", "HEALTHY");
        structured.put("echo", "resolved-secret");
        McpToolCallResponse response = new McpToolCallResponse(false, null, structured);
        JsonNode arguments = objectMapper.createObjectNode().put("channel", "ALIPAY");
        Runnable boundary = () -> {
        };
        when(callClient.callTool(
                eq(ENDPOINT),
                any(McpEndpointAuth.class),
                eq(REMOTE_TOOL),
                eq(arguments),
                eq(1000),
                eq(boundary)
        )).thenReturn(response);

        BuiltinToolHandler.HandlerResult result = realExecutor.execute(
                currentTool(objectMapper.readTree(SCHEMA), config(), 3000, 0, false, 1L),
                new McpToolExecutor.McpExecutionTarget(server, REMOTE_TOOL, 1000),
                arguments,
                1000,
                boundary
        );

        assertThat(result.data().get("status").asText()).isEqualTo("HEALTHY");
        assertThat(result.data().get("echo").asText()).isEqualTo("[REDACTED]");
        assertThat(result.data().toString()).doesNotContain("resolved-secret");
        verify(callClient).callTool(
                eq(ENDPOINT),
                eq(new McpEndpointAuth("BEARER_TOKEN", null, "agentflow.mcp.secrets.token")),
                eq(REMOTE_TOOL),
                eq(arguments),
                eq(1000),
                eq(boundary)
        );
    }

    @Test
    void shouldTranslateMcpTimeoutToToolTimeout() throws Exception {
        McpServer server = activeServer(4000);
        JsonNode arguments = objectMapper.createObjectNode();
        when(callClient.callTool(
                anyString(),
                any(McpEndpointAuth.class),
                anyString(),
                any(),
                anyInt(),
                any()
        )).thenThrow(new McpToolTimeoutException("MCP tool call timed out"));

        assertThatThrownBy(() -> executor.execute(
                currentTool(objectMapper.readTree(SCHEMA), config(), 3000, 0, false, 1L),
                new McpToolExecutor.McpExecutionTarget(server, REMOTE_TOOL, 1000),
                arguments,
                1000,
                null
        )).isInstanceOfSatisfying(ToolTaskExecutionException.class, exception -> {
            assertThat(exception.errorCode()).isEqualTo("TOOL_TIMEOUT");
            assertThat(exception.getMessage()).isEqualTo("MCP tool call timed out");
        });
        verify(normalizer, never()).normalize(anyString(), any(), anyString(), anyString());
    }

    private void assertBusinessError(
            ToolDefinition current,
            ToolSnapshot frozen,
            ErrorCode expected
    ) {
        assertThatThrownBy(() -> executor.validateAndResolveTarget(current, frozen))
                .isInstanceOfSatisfying(BusinessException.class, exception ->
                        assertThat(exception.getErrorCode()).isEqualTo(expected)
                );
    }

    private void assertDefinitionChanged(ToolDefinition current, ToolSnapshot frozen) {
        assertBusinessError(current, frozen, ErrorCode.TOOL_DEFINITION_CHANGED);
    }

    private McpServer activeServer(int timeoutMs) {
        McpServer server = new McpServer();
        server.setId(1L);
        server.setServerCode(SERVER_CODE);
        server.setTransportType("STREAMABLE_HTTP");
        server.setEndpointUrl(ENDPOINT);
        server.setAuthType("BEARER_TOKEN");
        server.setSecretRef("agentflow.mcp.secrets.token");
        server.setTimeoutMs(timeoutMs);
        server.setStatus("ACTIVE");
        return server;
    }

    private ObjectNode config() {
        ObjectNode config = objectMapper.createObjectNode();
        config.put("readonly", true);
        config.put("remoteToolName", REMOTE_TOOL);
        config.put("implementationVersion", IMPLEMENTATION_VERSION);
        config.put("schemaDrifted", false);
        config.put("remoteMissing", false);
        return config;
    }

    private ToolDefinition currentTool(
            JsonNode schema,
            JsonNode config,
            int timeoutMs,
            int retryCount,
            boolean requiresConfirmation,
            Long mcpServerId
    ) {
        return new ToolDefinition(
                270000000000000001L,
                REMOTE_TOOL,
                "Payment channel status",
                "description",
                "MCP",
                schema,
                objectMapper.createObjectNode(),
                config,
                timeoutMs,
                retryCount,
                requiresConfirmation,
                "MEDIUM",
                "ACTIVE",
                mcpServerId,
                SERVER_CODE,
                "Demo MCP"
        );
    }

    private ToolSnapshot frozenTool(
            JsonNode schema,
            String schemaHash,
            String implementationVersion,
            int timeoutMs
    ) {
        return new ToolSnapshot(
                "270000000000000001",
                REMOTE_TOOL,
                "Payment channel status",
                "description",
                schema,
                schemaHash,
                implementationVersion,
                timeoutMs,
                "MCP",
                "1",
                SERVER_CODE
        );
    }
}
