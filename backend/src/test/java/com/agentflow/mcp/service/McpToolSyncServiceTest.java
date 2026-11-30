package com.agentflow.mcp.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.infra.mcp.McpRemoteTool;
import com.agentflow.mcp.dto.McpSyncItemView;
import com.agentflow.mcp.dto.McpSyncResult;
import com.agentflow.mcp.model.McpServer;
import com.agentflow.mcp.model.McpToolDefinitionRow;
import com.agentflow.mcp.repository.McpServerMapper;
import com.agentflow.mcp.repository.McpToolDefinitionMapper;
import com.agentflow.tool.ToolSchemaFingerprint;
import com.agentflow.tool.adapter.mcp.McpToolSchemaValidator;
import com.agentflow.tool.adapter.mcp.McpToolSyncClient;
import com.agentflow.user.security.AuthenticatedUser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionOperations;

@ExtendWith(MockitoExtension.class)
class McpToolSyncServiceTest {

    private static final Clock CLOCK =
            Clock.fixed(Instant.parse("2026-11-30T00:00:00Z"), ZoneOffset.UTC);
    private static final String ENDPOINT = "https://mcp.example.com/mcp";

    @Mock
    private McpServerMapper mcpServerMapper;

    @Mock
    private McpToolDefinitionMapper mcpToolDefinitionMapper;

    @Mock
    private McpToolSyncClient mcpToolSyncClient;

    @Captor
    private ArgumentCaptor<McpToolDefinitionRow> toolRowCaptor;

    @Captor
    private ArgumentCaptor<String> configJsonCaptor;

    @Captor
    private ArgumentCaptor<String> syncStatusCaptor;

    @Captor
    private ArgumentCaptor<String> syncErrorCaptor;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private TrackingTransactionOperations transactionOperations;
    private McpToolSyncService service;

    @BeforeEach
    void setUp() {
        transactionOperations = new TrackingTransactionOperations();
        service = new McpToolSyncService(
                mcpServerMapper,
                mcpToolDefinitionMapper,
                mcpToolSyncClient,
                new McpToolSchemaValidator(),
                objectMapper,
                CLOCK,
                transactionOperations
        );
    }

    @AfterEach
    void tearDown() {
        assertThat(transactionOperations.depth.get())
                .as("all short transactions must be closed")
                .isZero();
    }

    @Test
    void shouldCreateNewToolsAsDisabledAndCallTheRemoteOutsideAnyTransaction() throws Exception {
        McpServer server = server("demo", "NONE", null);
        JsonNode schema = validSchema();
        List<McpRemoteTool> tools = List.of(
                new McpRemoteTool("payment_channel_status_query", "Payment status",
                        "Returns channel health", schema, true, false),
                new McpRemoteTool("merchant_risk_policy_query", "Merchant risk",
                        "Returns risk level", schema.deepCopy(), true, false)
        );
        when(mcpServerMapper.selectVisibleById(10L)).thenReturn(server);
        when(mcpServerMapper.selectVisibleByIdForUpdate(10L)).thenReturn(server);
        when(mcpToolDefinitionMapper.selectVisibleByServerId(10L)).thenReturn(List.of());
        when(mcpToolDefinitionMapper.selectVisibleByToolCode(anyString())).thenReturn(null);
        when(mcpToolSyncClient.listTools(any(), any(), anyInt(), anyInt())).thenAnswer(invocation -> {
            assertThat(transactionOperations.depth.get())
                    .as("external listTools must run outside any database transaction")
                    .isZero();
            return tools;
        });

        McpSyncResult result = service.sync(admin(), 10L);

        assertThat(result.createdCount()).isEqualTo(2);
        assertThat(result.skippedCount()).isZero();
        assertThat(result.driftedCount()).isZero();
        assertThat(result.missingCount()).isZero();
        assertThat(result.discoveredCount()).isEqualTo(2);
        assertThat(result.syncStatus()).isEqualTo("SUCCESS");
        assertThat(result.items()).extracting(McpSyncItemView::action)
                .containsExactly("CREATED", "CREATED");

        verify(mcpToolDefinitionMapper, times(2)).insertMcpTool(toolRowCaptor.capture());
        String schemaHash = ToolSchemaFingerprint.sha256(schema);
        for (McpToolDefinitionRow row : toolRowCaptor.getAllValues()) {
            assertThat(row.getStatus()).isEqualTo("DISABLED");
            assertThat(row.getType()).isEqualTo("MCP");
            assertThat(row.getMcpServerId()).isEqualTo(10L);
            assertThat(row.getRetryCount()).isZero();
            assertThat(row.getRequiresConfirmation()).isFalse();
            assertThat(row.getPermissionLevel()).isEqualTo("MEDIUM");
            assertThat(row.getTimeoutMs()).isEqualTo(5000);
            assertThat(row.getOutputSchemaJson()).isEqualTo("{}");
            JsonNode config = objectMapper.readTree(row.getConfigJson());
            assertThat(config.path("readonly").asBoolean()).isTrue();
            assertThat(config.path("schemaDrifted").asBoolean()).isFalse();
            assertThat(config.path("remoteMissing").asBoolean()).isFalse();
            assertThat(config.path("remoteSchemaHash").asText()).isEqualTo(schemaHash);
            assertThat(config.path("implementationVersion").asText())
                    .isEqualTo("mcp-v1:" + schemaHash.substring(0, 12));
            assertThat(config.get("pendingRemoteSchema").isNull()).isTrue();
            assertThat(config.path("lastSyncedAt").asText())
                    .isEqualTo(OffsetDateTime.now(CLOCK).toString());
        }
        verify(mcpServerMapper).updateSyncOutcome(
                eq(10L),
                eq(OffsetDateTime.now(CLOCK)),
                eq("SUCCESS"),
                isNull(),
                eq(OffsetDateTime.now(CLOCK))
        );
    }

    @Test
    void shouldDowngradeDriftToDisabledWithoutOverwritingTheStoredSchemaOrDescription()
            throws Exception {
        McpServer server = server("demo", "NONE", null);
        JsonNode oldSchema = objectMapper.readTree("""
                {"type":"object","properties":{"channelCode":{"type":"string","enum":["ALIPAY"]}}}
                """);
        JsonNode newSchema = objectMapper.readTree("""
                {"type":"object","properties":{"channelCode":{"type":"string","enum":["WECHAT_PAY"]}}}
                """);
        String oldSchemaHash = ToolSchemaFingerprint.sha256(oldSchema);
        String oldDescriptionHash = sha256Hex("Old description");
        String newSchemaHash = ToolSchemaFingerprint.sha256(newSchema);
        McpToolDefinitionRow existing = existingTool(
                "payment_channel_status_query",
                "Old description",
                oldSchema,
                oldSchemaHash,
                oldDescriptionHash,
                "ACTIVE"
        );
        when(mcpServerMapper.selectVisibleById(10L)).thenReturn(server);
        when(mcpServerMapper.selectVisibleByIdForUpdate(10L)).thenReturn(server);
        when(mcpToolDefinitionMapper.selectVisibleByServerId(10L)).thenReturn(List.of(existing));
        when(mcpToolSyncClient.listTools(any(), any(), anyInt(), anyInt())).thenReturn(List.of(
                new McpRemoteTool("payment_channel_status_query", "Payment status",
                        "New description", newSchema, true, false)
        ));

        McpSyncResult result = service.sync(admin(), 10L);

        assertThat(result.driftedCount()).isEqualTo(1);
        assertThat(result.createdCount()).isZero();
        assertThat(result.syncStatus()).isEqualTo("PARTIAL");
        assertThat(result.items()).extracting(McpSyncItemView::action).containsExactly("DRIFTED");
        assertThat(result.items().get(0).status()).isEqualTo("DISABLED");

        verify(mcpToolDefinitionMapper).updateMcpToolSyncState(
                eq(20L),
                anyString(),
                configJsonCaptor.capture(),
                eq(5000),
                eq("DISABLED"),
                eq(OffsetDateTime.now(CLOCK))
        );
        JsonNode config = objectMapper.readTree(configJsonCaptor.getValue());
        assertThat(config.path("schemaDrifted").asBoolean()).isTrue();
        assertThat(config.path("remoteMissing").asBoolean()).isFalse();
        assertThat(config.path("remoteSchemaHash").asText())
                .as("the accepted schema hash must not be overwritten")
                .isEqualTo(oldSchemaHash);
        assertThat(config.path("pendingRemoteSchemaHash").asText()).isEqualTo(newSchemaHash);
        assertThat(config.path("pendingRemoteDescription").asText()).isEqualTo("New description");
        assertThat(config.path("pendingRemoteSchema").get("properties").get("channelCode")
                .get("enum").get(0).asText()).isEqualTo("WECHAT_PAY");

        assertThat(existing.getInputSchemaJson()).isEqualTo(oldSchema.toString());
        assertThat(existing.getDescription()).isEqualTo("Old description");
        verify(mcpToolDefinitionMapper, never()).updateMcpToolAcceptDrift(
                any(), any(), any(), any(), any(), any()
        );
        verify(mcpToolDefinitionMapper, never()).insertMcpTool(any());
    }

    @Test
    void shouldDowngradeAnActiveToolWhenTheRemoteMutationBecomesDestructive() throws Exception {
        McpServer server = server("demo", "NONE", null);
        server.setTimeoutMs(9000);
        JsonNode schema = validSchema();
        String description = "Returns channel health";
        McpToolDefinitionRow existing = existingTool(
                "payment_channel_status_query",
                description,
                schema,
                ToolSchemaFingerprint.sha256(schema),
                sha256Hex(description),
                "ACTIVE"
        );
        when(mcpServerMapper.selectVisibleById(10L)).thenReturn(server);
        when(mcpServerMapper.selectVisibleByIdForUpdate(10L)).thenReturn(server);
        when(mcpToolDefinitionMapper.selectVisibleByServerId(10L)).thenReturn(List.of(existing));
        when(mcpToolSyncClient.listTools(any(), any(), anyInt(), anyInt())).thenReturn(List.of(
                new McpRemoteTool("payment_channel_status_query", "Payment status",
                        description, schema.deepCopy(), true, true)
        ));

        McpSyncResult result = service.sync(admin(), 10L);

        assertThat(result.skippedCount()).isEqualTo(1);
        assertThat(result.driftedCount()).isZero();
        assertThat(result.syncStatus()).isEqualTo("PARTIAL");
        McpSyncItemView item = result.items().get(0);
        assertThat(item.action()).isEqualTo("SKIPPED");
        assertThat(item.toolId()).isEqualTo("20");
        assertThat(item.toolCode()).isEqualTo(existing.getToolCode());
        assertThat(item.status()).isEqualTo("DISABLED");
        assertThat(item.readonly()).isFalse();
        assertThat(item.schemaDrifted()).isTrue();
        assertThat(item.reason()).isEqualTo("Only read-only MCP tools are allowed");

        verify(mcpToolDefinitionMapper).updateMcpToolSyncState(
                eq(20L),
                anyString(),
                configJsonCaptor.capture(),
                eq(9000),
                eq("DISABLED"),
                eq(OffsetDateTime.now(CLOCK))
        );
        JsonNode config = objectMapper.readTree(configJsonCaptor.getValue());
        assertThat(config.path("schemaDrifted").asBoolean()).isTrue();
        assertThat(config.path("readonly").asBoolean()).isFalse();
        assertThat(config.path("remoteMissing").asBoolean()).isFalse();
        assertThat(config.path("remoteSchemaHash").asText())
                .isEqualTo(ToolSchemaFingerprint.sha256(schema));
        assertThat(config.get("pendingRemoteSchema").isNull()).isTrue();
        assertThat(config.get("pendingRemoteSchemaHash").isNull()).isTrue();
        assertThat(config.get("pendingRemoteDescription").isNull()).isTrue();
        assertThat(config.get("pendingRemoteDescriptionHash").isNull()).isTrue();
        assertThat(existing.getInputSchemaJson()).isEqualTo(schema.toString());
        assertThat(existing.getDescription()).isEqualTo(description);
        verify(mcpToolDefinitionMapper, never()).insertMcpTool(any());
    }

    @Test
    void shouldDowngradeAnActiveToolWhenTheRemoteSchemaBecomesUnsupported() throws Exception {
        McpServer server = server("demo", "NONE", null);
        JsonNode oldSchema = validSchema();
        String description = "Returns channel health";
        McpToolDefinitionRow existing = existingTool(
                "payment_channel_status_query",
                description,
                oldSchema,
                ToolSchemaFingerprint.sha256(oldSchema),
                sha256Hex(description),
                "ACTIVE"
        );
        when(mcpServerMapper.selectVisibleById(10L)).thenReturn(server);
        when(mcpServerMapper.selectVisibleByIdForUpdate(10L)).thenReturn(server);
        when(mcpToolDefinitionMapper.selectVisibleByServerId(10L)).thenReturn(List.of(existing));
        when(mcpToolSyncClient.listTools(any(), any(), anyInt(), anyInt())).thenReturn(List.of(
                new McpRemoteTool("payment_channel_status_query", "Payment status",
                        description, unsupportedSchema(), true, false)
        ));

        McpSyncResult result = service.sync(admin(), 10L);

        assertThat(result.skippedCount()).isEqualTo(1);
        assertThat(result.syncStatus()).isEqualTo("PARTIAL");
        McpSyncItemView item = result.items().get(0);
        assertThat(item.action()).isEqualTo("SKIPPED");
        assertThat(item.toolId()).isEqualTo("20");
        assertThat(item.toolCode()).isEqualTo(existing.getToolCode());
        assertThat(item.status()).isEqualTo("DISABLED");
        assertThat(item.readonly()).isTrue();
        assertThat(item.schemaDrifted()).isTrue();
        assertThat(item.reason()).contains("unsupported schema type");

        verify(mcpToolDefinitionMapper).updateMcpToolSyncState(
                eq(20L),
                anyString(),
                configJsonCaptor.capture(),
                eq(5000),
                eq("DISABLED"),
                eq(OffsetDateTime.now(CLOCK))
        );
        JsonNode config = objectMapper.readTree(configJsonCaptor.getValue());
        assertThat(config.path("schemaDrifted").asBoolean()).isTrue();
        assertThat(config.path("readonly").asBoolean()).isTrue();
        assertThat(config.path("remoteMissing").asBoolean()).isFalse();
        assertThat(config.path("remoteSchemaHash").asText())
                .as("the accepted schema hash must be preserved")
                .isEqualTo(ToolSchemaFingerprint.sha256(oldSchema));
        assertThat(config.get("pendingRemoteSchema").isNull()).isTrue();
        assertThat(config.get("pendingRemoteSchemaHash").isNull()).isTrue();
        assertThat(existing.getInputSchemaJson()).isEqualTo(oldSchema.toString());
        assertThat(existing.getDescription()).isEqualTo(description);
        verify(mcpToolDefinitionMapper, never()).insertMcpTool(any());
    }

    @Test
    void shouldPropagateTheServerTimeoutWhenUpdatingAnExistingTool() throws Exception {
        McpServer server = server("demo", "NONE", null);
        server.setTimeoutMs(12000);
        JsonNode schema = validSchema();
        String description = "Returns channel health";
        McpToolDefinitionRow existing = existingTool(
                "payment_channel_status_query",
                description,
                schema,
                ToolSchemaFingerprint.sha256(schema),
                sha256Hex(description),
                "ACTIVE"
        );
        when(mcpServerMapper.selectVisibleById(10L)).thenReturn(server);
        when(mcpServerMapper.selectVisibleByIdForUpdate(10L)).thenReturn(server);
        when(mcpToolDefinitionMapper.selectVisibleByServerId(10L)).thenReturn(List.of(existing));
        when(mcpToolSyncClient.listTools(any(), any(), anyInt(), anyInt())).thenReturn(List.of(
                new McpRemoteTool("payment_channel_status_query", "Payment status",
                        description, schema.deepCopy(), true, false)
        ));

        McpSyncResult result = service.sync(admin(), 10L);

        assertThat(result.unchangedCount()).isEqualTo(1);
        verify(mcpToolDefinitionMapper).updateMcpToolSyncState(
                eq(20L),
                anyString(),
                anyString(),
                eq(12000),
                eq("ACTIVE"),
                eq(OffsetDateTime.now(CLOCK))
        );
    }

    @Test
    void shouldSkipUnsupportedSchemasAndNonReadonlyToolsAndMarkTheSyncPartial() {
        McpServer server = server("demo", "NONE", null);
        JsonNode unsupported = unsupportedSchema();
        List<McpRemoteTool> tools = List.of(
                new McpRemoteTool("unsupported_tool", null, "Unsupported", unsupported, true, false),
                new McpRemoteTool("write_tool", null, "Write tool", validSchema(), false, true),
                new McpRemoteTool("readonly_tool", null, "Read only", validSchema(), true, false)
        );
        when(mcpServerMapper.selectVisibleById(10L)).thenReturn(server);
        when(mcpServerMapper.selectVisibleByIdForUpdate(10L)).thenReturn(server);
        when(mcpToolDefinitionMapper.selectVisibleByServerId(10L)).thenReturn(List.of());
        when(mcpToolDefinitionMapper.selectVisibleByToolCode(anyString())).thenReturn(null);
        when(mcpToolSyncClient.listTools(any(), any(), anyInt(), anyInt())).thenReturn(tools);

        McpSyncResult result = service.sync(admin(), 10L);

        assertThat(result.skippedCount()).isEqualTo(2);
        assertThat(result.createdCount()).isEqualTo(1);
        assertThat(result.syncStatus()).isEqualTo("PARTIAL");
        assertThat(result.items()).extracting(McpSyncItemView::action)
                .containsExactly("SKIPPED", "SKIPPED", "CREATED");
        assertThat(result.items().get(0).reason()).contains("unsupported schema type");
        assertThat(result.items().get(1).reason()).isEqualTo("Only read-only MCP tools are allowed");
        verify(mcpToolDefinitionMapper, times(1)).insertMcpTool(any());
    }

    @Test
    void shouldMarkMissingToolsAsRemoteMissingAndDisabledWithoutDeletingThem() throws Exception {
        McpServer server = server("demo", "NONE", null);
        JsonNode schema = validSchema();
        McpToolDefinitionRow existing = existingTool(
                "gone_tool",
                "Gone tool",
                schema,
                ToolSchemaFingerprint.sha256(schema),
                sha256Hex("Gone tool"),
                "ACTIVE"
        );
        when(mcpServerMapper.selectVisibleById(10L)).thenReturn(server);
        when(mcpServerMapper.selectVisibleByIdForUpdate(10L)).thenReturn(server);
        when(mcpToolDefinitionMapper.selectVisibleByServerId(10L)).thenReturn(List.of(existing));
        when(mcpToolSyncClient.listTools(any(), any(), anyInt(), anyInt())).thenReturn(List.of());

        McpSyncResult result = service.sync(admin(), 10L);

        assertThat(result.missingCount()).isEqualTo(1);
        assertThat(result.syncStatus()).isEqualTo("PARTIAL");
        assertThat(result.items()).extracting(McpSyncItemView::action).containsExactly("MISSING");
        assertThat(result.items().get(0).status()).isEqualTo("DISABLED");

        verify(mcpToolDefinitionMapper).updateMcpToolSyncState(
                eq(20L),
                anyString(),
                configJsonCaptor.capture(),
                eq(5000),
                eq("DISABLED"),
                eq(OffsetDateTime.now(CLOCK))
        );
        JsonNode config = objectMapper.readTree(configJsonCaptor.getValue());
        assertThat(config.path("remoteMissing").asBoolean()).isTrue();
        assertThat(config.path("lastSyncedAt").asText())
                .isEqualTo(OffsetDateTime.now(CLOCK).toString());
        verify(mcpToolDefinitionMapper, never()).insertMcpTool(any());
    }

    @Test
    void shouldRecordAFailedOutcomeWithASafeErrorThatDoesNotLeakTheSecretReference() {
        McpServer server = server("demo", "BEARER_TOKEN", "AGENTFLOW_MCP_SECRET_DEMO");
        when(mcpServerMapper.selectVisibleById(10L)).thenReturn(server);
        when(mcpToolSyncClient.listTools(any(), any(), anyInt(), anyInt()))
                .thenThrow(new BusinessException(
                        ErrorCode.MCP_SECRET_NOT_CONFIGURED,
                        "Referenced MCP secret is not configured"
                ));

        assertThatThrownBy(() -> service.sync(admin(), 10L))
                .isInstanceOfSatisfying(BusinessException.class, ex ->
                        assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.MCP_SECRET_NOT_CONFIGURED));

        verify(mcpServerMapper).updateSyncOutcome(
                eq(10L),
                eq(OffsetDateTime.now(CLOCK)),
                syncStatusCaptor.capture(),
                syncErrorCaptor.capture(),
                eq(OffsetDateTime.now(CLOCK))
        );
        assertThat(syncStatusCaptor.getValue()).isEqualTo("FAILED");
        assertThat(syncErrorCaptor.getValue())
                .isEqualTo("Referenced MCP secret is not configured")
                .doesNotContain("AGENTFLOW_MCP_SECRET_DEMO");
        assertThat(syncErrorCaptor.getValue().length()).isLessThanOrEqualTo(500);
        verify(mcpServerMapper, never()).selectVisibleByIdForUpdate(any());
    }

    @Test
    void shouldRejectAConcurrentSyncForTheSameServer() throws Exception {
        McpServer server = server("demo", "NONE", null);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(mcpServerMapper.selectVisibleById(10L)).thenReturn(server);
        when(mcpServerMapper.selectVisibleByIdForUpdate(10L)).thenReturn(server);
        when(mcpToolDefinitionMapper.selectVisibleByServerId(10L)).thenReturn(List.of());
        when(mcpToolSyncClient.listTools(any(), any(), anyInt(), anyInt())).thenAnswer(invocation -> {
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("timed out waiting for the release latch");
            }
            return List.of();
        });

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<McpSyncResult> first = executor.submit(() -> service.sync(admin(), 10L));
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

            assertThatThrownBy(() -> service.sync(admin(), 10L))
                    .isInstanceOfSatisfying(BusinessException.class, ex ->
                            assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.MCP_SYNC_IN_PROGRESS));

            release.countDown();
            assertThat(first.get(5, TimeUnit.SECONDS).syncStatus()).isEqualTo("SUCCESS");
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    private McpToolDefinitionRow existingTool(
            String remoteToolName,
            String description,
            JsonNode schema,
            String schemaHash,
            String descriptionHash,
            String status
    ) throws Exception {
        ObjectNode config = objectMapper.createObjectNode();
        config.put("remoteToolName", remoteToolName);
        config.put("readonly", true);
        config.put("implementationVersion", "mcp-v1:" + schemaHash.substring(0, 12));
        config.put("remoteSchemaHash", schemaHash);
        config.put("remoteDescriptionHash", descriptionHash);
        config.put("schemaDrifted", false);
        config.put("remoteMissing", false);
        config.put("lastSyncedAt", "2026-11-01T00:00:00Z");

        McpToolDefinitionRow row = new McpToolDefinitionRow();
        row.setId(20L);
        row.setMcpServerId(10L);
        row.setToolCode("mcp__demo__" + remoteToolName);
        row.setName(remoteToolName);
        row.setDescription(description);
        row.setType("MCP");
        row.setInputSchemaJson(schema.toString());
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

    private static String sha256Hex(String value) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            return java.util.HexFormat.of().formatHex(
                    digest.digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8))
            );
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static McpServer server(String serverCode, String authType, String secretRef) {
        McpServer server = new McpServer();
        server.setId(10L);
        server.setServerCode(serverCode);
        server.setName("Demo server");
        server.setDescription("");
        server.setTransportType("STREAMABLE_HTTP");
        server.setEndpointUrl(ENDPOINT);
        server.setAuthType(authType);
        server.setSecretRef(secretRef);
        server.setTimeoutMs(5000);
        server.setMaxTools(32);
        server.setStatus("ACTIVE");
        server.setCreatedAt(OffsetDateTime.now(CLOCK));
        server.setUpdatedAt(OffsetDateTime.now(CLOCK));
        return server;
    }

    private static AuthenticatedUser admin() {
        return new AuthenticatedUser(1L, "admin", "Admin", "ADMIN");
    }

    private static final class TrackingTransactionOperations implements TransactionOperations {
        private final AtomicInteger depth = new AtomicInteger();

        @Override
        public <T> T execute(TransactionCallback<T> action) {
            depth.incrementAndGet();
            try {
                TransactionStatus status = new SimpleTransactionStatus();
                return action.doInTransaction(status);
            } finally {
                depth.decrementAndGet();
            }
        }
    }
}
