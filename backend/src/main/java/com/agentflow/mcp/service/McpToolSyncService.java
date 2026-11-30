package com.agentflow.mcp.service;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.infra.mcp.McpEndpointAuth;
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
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Orchestrates one MCP {@code initialize + tools/list} synchronization.
 *
 * <p>The class is intentionally NOT transactional: external network I/O must never hold a database
 * transaction or connection. It uses a short read transaction to snapshot the server, performs the
 * remote listing with no transaction active, then applies all row changes inside one short write
 * transaction.
 */
@Service
public class McpToolSyncService {

    static final int MAX_REMOTE_TOOL_NAME_LENGTH = 128;
    static final int MAX_TOOL_CODE_LENGTH = 128;
    static final int MAX_TOOL_NAME_LENGTH = 128;
    static final int MAX_TOOL_DESCRIPTION_LENGTH = 4000;
    static final int MAX_SYNC_ERROR_LENGTH = 500;
    static final String FAILED_STATUS = "FAILED";
    static final String PARTIAL_STATUS = "PARTIAL";
    static final String SUCCESS_STATUS = "SUCCESS";
    static final String DEFAULT_SYNC_ERROR = "MCP server sync failed";

    private static final Pattern NORMALIZED_NAME_PATTERN = Pattern.compile("^[a-z0-9_-]+$");
    private static final int DEFAULT_TIMEOUT_MS = 5000;

    private final McpServerMapper mcpServerMapper;
    private final McpToolDefinitionMapper mcpToolDefinitionMapper;
    private final McpToolSyncClient mcpToolSyncClient;
    private final McpToolSchemaValidator schemaValidator;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final TransactionOperations transactionOperations;
    private final Set<Long> inProgressServerIds = ConcurrentHashMap.newKeySet();

    @Autowired
    public McpToolSyncService(
            McpServerMapper mcpServerMapper,
            McpToolDefinitionMapper mcpToolDefinitionMapper,
            McpToolSyncClient mcpToolSyncClient,
            McpToolSchemaValidator schemaValidator,
            ObjectMapper objectMapper,
            Clock clock,
            PlatformTransactionManager transactionManager
    ) {
        this(
                mcpServerMapper,
                mcpToolDefinitionMapper,
                mcpToolSyncClient,
                schemaValidator,
                objectMapper,
                clock,
                shortTransactionOperations(transactionManager)
        );
    }

    McpToolSyncService(
            McpServerMapper mcpServerMapper,
            McpToolDefinitionMapper mcpToolDefinitionMapper,
            McpToolSyncClient mcpToolSyncClient,
            McpToolSchemaValidator schemaValidator,
            ObjectMapper objectMapper,
            Clock clock,
            TransactionOperations transactionOperations
    ) {
        this.mcpServerMapper = Objects.requireNonNull(mcpServerMapper, "mcpServerMapper must not be null");
        this.mcpToolDefinitionMapper = Objects.requireNonNull(
                mcpToolDefinitionMapper,
                "mcpToolDefinitionMapper must not be null"
        );
        this.mcpToolSyncClient = Objects.requireNonNull(mcpToolSyncClient, "mcpToolSyncClient must not be null");
        this.schemaValidator = Objects.requireNonNull(schemaValidator, "schemaValidator must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
        this.transactionOperations = Objects.requireNonNull(
                transactionOperations,
                "transactionOperations must not be null"
        );
    }

    public McpSyncResult sync(AuthenticatedUser currentUser, Long serverId) {
        McpAdminGuard.requireAdmin(currentUser);
        McpAdminGuard.requirePositiveId(serverId, "serverId");

        McpServer server = transactionOperations.execute(
                status -> mcpServerMapper.selectVisibleById(serverId)
        );
        if (server == null) {
            throw new BusinessException(ErrorCode.MCP_SERVER_NOT_FOUND);
        }

        if (!inProgressServerIds.add(serverId)) {
            throw new BusinessException(ErrorCode.MCP_SYNC_IN_PROGRESS);
        }
        try {
            List<McpRemoteTool> remoteTools = listRemoteTools(server);
            return transactionOperations.execute(status -> applySync(serverId, remoteTools));
        } finally {
            inProgressServerIds.remove(serverId);
        }
    }

    private List<McpRemoteTool> listRemoteTools(McpServer server) {
        try {
            List<McpRemoteTool> tools = mcpToolSyncClient.listTools(
                    server.getEndpointUrl(),
                    new McpEndpointAuth(
                            server.getAuthType(),
                            server.getAuthHeaderName(),
                            server.getSecretRef()
                    ),
                    timeoutMs(server),
                    maxTools(server)
            );
            return tools == null ? List.of() : tools;
        } catch (BusinessException exception) {
            recordFailure(
                    server.getId(),
                    safeSyncError(exception.getMessage(), exception.getErrorCode().getMessage())
            );
            throw exception;
        } catch (RuntimeException exception) {
            recordFailure(server.getId(), DEFAULT_SYNC_ERROR);
            throw new BusinessException(ErrorCode.MCP_SYNC_FAILED);
        }
    }

    private void recordFailure(Long serverId, String safeError) {
        OffsetDateTime now = now();
        transactionOperations.executeWithoutResult(status -> mcpServerMapper.updateSyncOutcome(
                serverId,
                now,
                FAILED_STATUS,
                safeError,
                now
        ));
    }

    private McpSyncResult applySync(Long serverId, List<McpRemoteTool> remoteTools) {
        McpServer server = mcpServerMapper.selectVisibleByIdForUpdate(serverId);
        if (server == null) {
            throw new BusinessException(ErrorCode.MCP_SERVER_NOT_FOUND);
        }

        OffsetDateTime now = now();
        int timeoutMs = timeoutMs(server);
        int maxTools = maxTools(server);
        List<McpToolDefinitionRow> existingRows =
                mcpToolDefinitionMapper.selectVisibleByServerId(serverId);
        Map<String, ExistingTool> existingByRemoteName = new HashMap<>();
        for (McpToolDefinitionRow row : existingRows) {
            ObjectNode config = readConfig(row.getConfigJson());
            String remoteToolName = textOrNull(config, "remoteToolName");
            if (remoteToolName != null) {
                existingByRemoteName.put(remoteToolName, new ExistingTool(row, config));
            }
        }

        int createdCount = 0;
        int updatedCount = 0;
        int unchangedCount = 0;
        int driftedCount = 0;
        int skippedCount = 0;
        int missingCount = 0;
        int acceptedCount = 0;
        Set<String> observedRemoteNames = new HashSet<>();
        Set<String> seenRemoteNames = new HashSet<>();
        List<McpSyncItemView> items = new ArrayList<>();

        for (McpRemoteTool remoteTool : remoteTools) {
            String remoteToolName = remoteTool.name() == null ? null : remoteTool.name().trim();
            if (remoteToolName != null && !remoteToolName.isBlank()) {
                observedRemoteNames.add(remoteToolName);
            }
            if (remoteToolName == null
                    || remoteToolName.isBlank()
                    || remoteToolName.length() > MAX_REMOTE_TOOL_NAME_LENGTH) {
                skippedCount++;
                items.add(skipped(remoteTool, remoteToolName, "Remote tool name is invalid"));
                continue;
            }
            if (!seenRemoteNames.add(remoteToolName)) {
                skippedCount++;
                items.add(skipped(remoteTool, remoteToolName, "Duplicate remote tool name"));
                continue;
            }

            String normalizedRemoteName = normalizeRemoteName(remoteToolName);
            String toolCode = "mcp__" + server.getServerCode() + "__" + normalizedRemoteName;
            if (normalizedRemoteName.isEmpty()
                    || !NORMALIZED_NAME_PATTERN.matcher(normalizedRemoteName).matches()
                    || normalizedRemoteName.length() > MAX_REMOTE_TOOL_NAME_LENGTH
                    || toolCode.length() > MAX_TOOL_CODE_LENGTH) {
                skippedCount++;
                items.add(skipped(remoteTool, remoteToolName, "Remote tool name cannot be normalized"));
                continue;
            }

            ExistingTool existing = existingByRemoteName.get(remoteToolName);
            if (existing == null && acceptedCount >= maxTools) {
                skippedCount++;
                items.add(skipped(remoteTool, remoteToolName, "Server maxTools limit reached"));
                continue;
            }

            boolean readOnly = remoteTool.readOnlyHint() && !remoteTool.destructiveHint();
            String description = remoteTool.description() == null
                    ? ""
                    : remoteTool.description().trim();
            if (description.isEmpty() || description.length() > MAX_TOOL_DESCRIPTION_LENGTH) {
                skippedCount++;
                items.add(existing == null
                        ? skipped(remoteTool, remoteToolName, "MCP tool description is required")
                        : downgradeExistingOnInvalidMutation(
                                existing,
                                remoteToolName,
                                readOnly,
                                "MCP tool description is required",
                                now,
                                timeoutMs
                        ));
                continue;
            }

            if (!readOnly) {
                skippedCount++;
                items.add(existing == null
                        ? skipped(remoteTool, remoteToolName, "Only read-only MCP tools are allowed")
                        : downgradeExistingOnInvalidMutation(
                                existing,
                                remoteToolName,
                                readOnly,
                                "Only read-only MCP tools are allowed",
                                now,
                                timeoutMs
                        ));
                continue;
            }

            Optional<String> schemaViolation =
                    schemaValidator.findViolation(remoteTool.inputSchema());
            if (schemaViolation.isPresent()) {
                skippedCount++;
                items.add(existing == null
                        ? skipped(remoteTool, remoteToolName, schemaViolation.get())
                        : downgradeExistingOnInvalidMutation(
                                existing,
                                remoteToolName,
                                readOnly,
                                schemaViolation.get(),
                                now,
                                timeoutMs
                        ));
                continue;
            }

            String remoteSchemaHash = ToolSchemaFingerprint.sha256(remoteTool.inputSchema());
            String remoteDescriptionHash = sha256Hex(description);
            String toolName = toolDisplayName(remoteTool, remoteToolName);

            if (existing == null) {
                if (mcpToolDefinitionMapper.selectVisibleByToolCode(toolCode) != null) {
                    skippedCount++;
                    items.add(skipped(
                            remoteTool,
                            remoteToolName,
                            "Tool code conflicts with an existing platform tool"
                    ));
                    continue;
                }
                McpToolDefinitionRow row = newToolRow(
                        serverId,
                        toolCode,
                        toolName,
                        description,
                        remoteToolName,
                        remoteTool.inputSchema(),
                        remoteSchemaHash,
                        remoteDescriptionHash,
                        now,
                        timeoutMs
                );
                mcpToolDefinitionMapper.insertMcpTool(row);
                createdCount++;
                acceptedCount++;
                items.add(new McpSyncItemView(
                        remoteToolName,
                        String.valueOf(row.getId()),
                        toolCode,
                        "CREATED",
                        "DISABLED",
                        true,
                        false,
                        null
                ));
                continue;
            }

            McpToolDefinitionRow row = existing.row();
            ObjectNode config = existing.config().deepCopy();
            String persistedSchemaHash = textOrNull(config, "remoteSchemaHash");
            String persistedDescriptionHash = textOrNull(config, "remoteDescriptionHash");
            boolean schemaChanged = !Objects.equals(persistedSchemaHash, remoteSchemaHash);
            boolean descriptionChanged = !Objects.equals(persistedDescriptionHash, remoteDescriptionHash);

            if (schemaChanged || descriptionChanged) {
                config.put("remoteToolName", remoteToolName);
                config.put("readonly", true);
                config.put("schemaDrifted", true);
                config.set("pendingRemoteSchema", remoteTool.inputSchema().deepCopy());
                config.put("pendingRemoteSchemaHash", remoteSchemaHash);
                config.put("pendingRemoteDescription", description);
                config.put("pendingRemoteDescriptionHash", remoteDescriptionHash);
                config.put("remoteMissing", false);
                config.put("lastSyncedAt", now.toString());
                mcpToolDefinitionMapper.updateMcpToolSyncState(
                        row.getId(),
                        toolName,
                        config.toString(),
                        timeoutMs,
                        "DISABLED",
                        now
                );
                driftedCount++;
                acceptedCount++;
                items.add(new McpSyncItemView(
                        remoteToolName,
                        String.valueOf(row.getId()),
                        toolCode,
                        "DRIFTED",
                        "DISABLED",
                        true,
                        true,
                        null
                ));
                continue;
            }

            boolean wasDrifted = config.path("schemaDrifted").asBoolean(false);
            boolean wasMissing = config.path("remoteMissing").asBoolean(false);
            if (wasDrifted || wasMissing) {
                config.put("remoteToolName", remoteToolName);
                config.put("readonly", true);
                config.put("schemaDrifted", false);
                config.put("remoteMissing", false);
                config.putNull("pendingRemoteSchema");
                config.putNull("pendingRemoteSchemaHash");
                config.putNull("pendingRemoteDescription");
                config.putNull("pendingRemoteDescriptionHash");
                config.put("lastSyncedAt", now.toString());
                mcpToolDefinitionMapper.updateMcpToolSyncState(
                        row.getId(),
                        toolName,
                        config.toString(),
                        timeoutMs,
                        row.getStatus(),
                        now
                );
                updatedCount++;
                acceptedCount++;
                items.add(new McpSyncItemView(
                        remoteToolName,
                        String.valueOf(row.getId()),
                        toolCode,
                        "UPDATED",
                        row.getStatus(),
                        true,
                        false,
                        null
                ));
                continue;
            }

            config.put("remoteToolName", remoteToolName);
            config.put("lastSyncedAt", now.toString());
            mcpToolDefinitionMapper.updateMcpToolSyncState(
                    row.getId(),
                    toolName,
                    config.toString(),
                    timeoutMs,
                    row.getStatus(),
                    now
            );
            unchangedCount++;
            acceptedCount++;
            items.add(new McpSyncItemView(
                    remoteToolName,
                    String.valueOf(row.getId()),
                    toolCode,
                    "UNCHANGED",
                    row.getStatus(),
                    true,
                    false,
                    null
            ));
        }

        for (ExistingTool existing : existingByRemoteName.values()) {
            String remoteToolName = textOrNull(existing.config(), "remoteToolName");
            if (remoteToolName == null || observedRemoteNames.contains(remoteToolName)) {
                continue;
            }
            ObjectNode config = existing.config().deepCopy();
            config.put("remoteToolName", remoteToolName);
            config.put("remoteMissing", true);
            config.put("lastSyncedAt", now.toString());
            McpToolDefinitionRow row = existing.row();
            mcpToolDefinitionMapper.updateMcpToolSyncState(
                    row.getId(),
                    row.getName(),
                    config.toString(),
                    timeoutMs,
                    "DISABLED",
                    now
            );
            missingCount++;
            items.add(new McpSyncItemView(
                    remoteToolName,
                    String.valueOf(row.getId()),
                    row.getToolCode(),
                    "MISSING",
                    "DISABLED",
                    config.path("readonly").asBoolean(false),
                    config.path("schemaDrifted").asBoolean(false),
                    null
            ));
        }

        String syncStatus = skippedCount > 0 || driftedCount > 0 || missingCount > 0
                ? PARTIAL_STATUS
                : SUCCESS_STATUS;
        mcpServerMapper.updateSyncOutcome(serverId, now, syncStatus, null, now);
        return new McpSyncResult(
                now,
                syncStatus,
                remoteTools.size(),
                createdCount,
                updatedCount,
                unchangedCount,
                driftedCount,
                skippedCount,
                missingCount,
                items
        );
    }

    private McpToolDefinitionRow newToolRow(
            Long serverId,
            String toolCode,
            String toolName,
            String description,
            String remoteToolName,
            JsonNode inputSchema,
            String remoteSchemaHash,
            String remoteDescriptionHash,
            OffsetDateTime now,
            int timeoutMs
    ) {
        ObjectNode config = objectMapper.createObjectNode();
        config.put("remoteToolName", remoteToolName);
        config.put("readonly", true);
        config.put("implementationVersion", implementationVersion(remoteSchemaHash));
        config.put("remoteSchemaHash", remoteSchemaHash);
        config.put("remoteDescriptionHash", remoteDescriptionHash);
        config.put("schemaDrifted", false);
        config.putNull("pendingRemoteSchema");
        config.putNull("pendingRemoteSchemaHash");
        config.putNull("pendingRemoteDescription");
        config.putNull("pendingRemoteDescriptionHash");
        config.put("remoteMissing", false);
        config.put("lastSyncedAt", now.toString());

        McpToolDefinitionRow row = new McpToolDefinitionRow();
        row.setId(IdWorker.getId());
        row.setMcpServerId(serverId);
        row.setToolCode(toolCode);
        row.setName(toolName);
        row.setDescription(description);
        row.setType("MCP");
        row.setInputSchemaJson(inputSchema.toString());
        row.setOutputSchemaJson("{}");
        row.setConfigJson(config.toString());
        row.setTimeoutMs(timeoutMs);
        row.setRetryCount(0);
        row.setRequiresConfirmation(false);
        row.setPermissionLevel("MEDIUM");
        row.setStatus("DISABLED");
        row.setCreatedAt(now);
        row.setUpdatedAt(now);
        return row;
    }

    private static McpSyncItemView skipped(
            McpRemoteTool tool,
            String remoteToolName,
            String reason
    ) {
        return new McpSyncItemView(
                remoteToolName,
                null,
                null,
                "SKIPPED",
                null,
                tool.readOnlyHint() && !tool.destructiveHint(),
                false,
                reason
        );
    }

    private McpSyncItemView downgradeExistingOnInvalidMutation(
            ExistingTool existing,
            String remoteToolName,
            boolean readOnly,
            String reason,
            OffsetDateTime now,
            int timeoutMs
    ) {
        McpToolDefinitionRow row = existing.row();
        ObjectNode config = existing.config().deepCopy();
        config.put("remoteToolName", remoteToolName);
        config.put("readonly", readOnly);
        config.put("schemaDrifted", true);
        config.put("remoteMissing", false);
        config.putNull("pendingRemoteSchema");
        config.putNull("pendingRemoteSchemaHash");
        config.putNull("pendingRemoteDescription");
        config.putNull("pendingRemoteDescriptionHash");
        config.put("lastSyncedAt", now.toString());
        mcpToolDefinitionMapper.updateMcpToolSyncState(
                row.getId(),
                row.getName(),
                config.toString(),
                timeoutMs,
                "DISABLED",
                now
        );
        return new McpSyncItemView(
                remoteToolName,
                String.valueOf(row.getId()),
                row.getToolCode(),
                "SKIPPED",
                "DISABLED",
                readOnly,
                true,
                reason
        );
    }

    private ObjectNode readConfig(String configJson) {
        if (configJson == null || configJson.isBlank()) {
            return objectMapper.createObjectNode();
        }
        try {
            JsonNode node = objectMapper.readTree(configJson);
            return node != null && node.isObject()
                    ? (ObjectNode) node
                    : objectMapper.createObjectNode();
        } catch (Exception exception) {
            return objectMapper.createObjectNode();
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        if (node == null || !node.has(field)) {
            return null;
        }
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.textValue() : null;
    }

    private static String normalizeRemoteName(String remoteToolName) {
        String lower = remoteToolName.toLowerCase(Locale.ROOT);
        StringBuilder normalized = new StringBuilder(lower.length());
        for (int index = 0; index < lower.length(); index++) {
            char character = lower.charAt(index);
            if ((character >= 'a' && character <= 'z')
                    || (character >= '0' && character <= '9')
                    || character == '_'
                    || character == '-') {
                normalized.append(character);
            } else {
                normalized.append('_');
            }
        }
        return normalized.toString();
    }

    private static String toolDisplayName(McpRemoteTool tool, String remoteToolName) {
        if (tool.title() != null) {
            String title = tool.title().trim();
            if (!title.isEmpty() && title.length() <= MAX_TOOL_NAME_LENGTH) {
                return title;
            }
        }
        return remoteToolName.length() <= MAX_TOOL_NAME_LENGTH
                ? remoteToolName
                : remoteToolName.substring(0, MAX_TOOL_NAME_LENGTH);
    }

    static String implementationVersion(String remoteSchemaHash) {
        return "mcp-v1:" + remoteSchemaHash.substring(0, 12);
    }

    private static int timeoutMs(McpServer server) {
        return server.getTimeoutMs() == null ? DEFAULT_TIMEOUT_MS : server.getTimeoutMs();
    }

    private static int maxTools(McpServer server) {
        return server.getMaxTools() == null ? 32 : server.getMaxTools();
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(
                    digest.digest(value.getBytes(StandardCharsets.UTF_8))
            );
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }

    static String safeSyncError(String message, String fallback) {
        String candidate = message;
        if (candidate == null || candidate.isBlank()) {
            candidate = fallback;
        }
        if (candidate == null || candidate.isBlank()) {
            candidate = DEFAULT_SYNC_ERROR;
        }
        return candidate.length() <= MAX_SYNC_ERROR_LENGTH
                ? candidate
                : candidate.substring(0, MAX_SYNC_ERROR_LENGTH);
    }

    private OffsetDateTime now() {
        return OffsetDateTime.now(clock);
    }

    private static TransactionOperations shortTransactionOperations(
            PlatformTransactionManager transactionManager
    ) {
        Objects.requireNonNull(transactionManager, "transactionManager must not be null");
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return template;
    }

    private record ExistingTool(McpToolDefinitionRow row, ObjectNode config) {
    }
}
