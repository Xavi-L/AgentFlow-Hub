package com.agentflow.mcp.service;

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
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** ADMIN-only review surface for synchronized MCP tools (enable / disable / accept-drift). */
@Service
public class McpToolGovernanceService {

    static final String MCP_TYPE = "MCP";
    static final String STATUS_ACTIVE = "ACTIVE";
    static final String STATUS_DISABLED = "DISABLED";

    private final McpToolDefinitionMapper mcpToolDefinitionMapper;
    private final McpServerMapper mcpServerMapper;
    private final McpToolSchemaValidator schemaValidator;
    private final McpViewMapper viewMapper;
    private final ObjectMapper objectMapper;
    private final Clock clock;

    public McpToolGovernanceService(
            McpToolDefinitionMapper mcpToolDefinitionMapper,
            McpServerMapper mcpServerMapper,
            McpToolSchemaValidator schemaValidator,
            McpViewMapper viewMapper,
            ObjectMapper objectMapper,
            Clock clock
    ) {
        this.mcpToolDefinitionMapper = Objects.requireNonNull(
                mcpToolDefinitionMapper,
                "mcpToolDefinitionMapper must not be null"
        );
        this.mcpServerMapper = Objects.requireNonNull(mcpServerMapper, "mcpServerMapper must not be null");
        this.schemaValidator = Objects.requireNonNull(schemaValidator, "schemaValidator must not be null");
        this.viewMapper = Objects.requireNonNull(viewMapper, "viewMapper must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Transactional(readOnly = true)
    public List<McpToolView> listServerTools(AuthenticatedUser currentUser, Long serverId) {
        McpAdminGuard.requireAdmin(currentUser);
        McpAdminGuard.requirePositiveId(serverId, "serverId");
        if (mcpServerMapper.selectVisibleById(serverId) == null) {
            throw new BusinessException(ErrorCode.MCP_SERVER_NOT_FOUND);
        }
        return mcpToolDefinitionMapper.selectVisibleByServerId(serverId).stream()
                .map(viewMapper::toToolView)
                .toList();
    }

    @Transactional
    public McpToolView enableMcpTool(AuthenticatedUser currentUser, Long toolId) {
        McpAdminGuard.requireAdmin(currentUser);
        McpAdminGuard.requirePositiveId(toolId, "toolId");
        McpToolDefinitionRow row = requireMcpToolForUpdate(toolId);

        McpServer server = mcpServerMapper.selectVisibleById(row.getMcpServerId());
        if (server == null) {
            throw new BusinessException(ErrorCode.MCP_SERVER_NOT_FOUND);
        }
        if (!STATUS_ACTIVE.equals(server.getStatus())) {
            throw new BusinessException(ErrorCode.MCP_SERVER_DISABLED);
        }

        ObjectNode config = readConfig(row.getConfigJson());
        if (config.path("schemaDrifted").asBoolean(false)) {
            throw new BusinessException(ErrorCode.MCP_TOOL_SCHEMA_DRIFT);
        }
        boolean readonly = config.path("readonly").asBoolean(false);
        boolean remoteMissing = config.path("remoteMissing").asBoolean(false);
        int retryCount = row.getRetryCount() == null ? 0 : row.getRetryCount();
        boolean requiresConfirmation = Boolean.TRUE.equals(row.getRequiresConfirmation());
        if (!readonly || remoteMissing || retryCount != 0 || requiresConfirmation) {
            throw new BusinessException(ErrorCode.MCP_TOOL_NOT_ENABLEABLE);
        }

        schemaValidator.requireSupported(readJsonOrNull(row.getInputSchemaJson()));

        OffsetDateTime now = now();
        mcpToolDefinitionMapper.updateMcpToolStatus(toolId, STATUS_ACTIVE, now);
        row.setStatus(STATUS_ACTIVE);
        row.setUpdatedAt(now);
        return viewMapper.toToolView(row);
    }

    @Transactional
    public McpToolView disableMcpTool(AuthenticatedUser currentUser, Long toolId) {
        McpAdminGuard.requireAdmin(currentUser);
        McpAdminGuard.requirePositiveId(toolId, "toolId");
        McpToolDefinitionRow row = requireMcpToolForUpdate(toolId);

        OffsetDateTime now = now();
        mcpToolDefinitionMapper.updateMcpToolStatus(toolId, STATUS_DISABLED, now);
        row.setStatus(STATUS_DISABLED);
        row.setUpdatedAt(now);
        return viewMapper.toToolView(row);
    }

    @Transactional
    public McpToolView acceptDrift(AuthenticatedUser currentUser, Long toolId) {
        McpAdminGuard.requireAdmin(currentUser);
        McpAdminGuard.requirePositiveId(toolId, "toolId");
        McpToolDefinitionRow row = requireMcpToolForUpdate(toolId);

        ObjectNode config = readConfig(row.getConfigJson());
        JsonNode pendingRemoteSchema = config.get("pendingRemoteSchema");
        boolean drifted = config.path("schemaDrifted").asBoolean(false);
        if (!drifted
                || pendingRemoteSchema == null
                || pendingRemoteSchema.isNull()
                || !pendingRemoteSchema.isObject()) {
            throw new BusinessException(ErrorCode.MCP_TOOL_NOT_DRIFTED);
        }

        schemaValidator.requireSupported(pendingRemoteSchema);

        String pendingRemoteDescription = textOrNull(config, "pendingRemoteDescription");
        String newDescription = pendingRemoteDescription == null
                ? row.getDescription()
                : pendingRemoteDescription;
        String newSchemaHash = textOrNull(config, "pendingRemoteSchemaHash");
        if (newSchemaHash == null) {
            newSchemaHash = ToolSchemaFingerprint.sha256(pendingRemoteSchema);
        }
        String newDescriptionHash = textOrNull(config, "pendingRemoteDescriptionHash");
        if (newDescriptionHash == null) {
            newDescriptionHash = sha256Hex(newDescription == null ? "" : newDescription);
        }

        config.put("remoteSchemaHash", newSchemaHash);
        config.put("remoteDescriptionHash", newDescriptionHash);
        config.put("implementationVersion", "mcp-v1:" + newSchemaHash.substring(0, 12));
        config.put("schemaDrifted", false);
        if (!config.path("remoteMissing").asBoolean(false)) {
            config.put("remoteMissing", false);
        }
        config.putNull("pendingRemoteSchema");
        config.putNull("pendingRemoteSchemaHash");
        config.putNull("pendingRemoteDescription");
        config.putNull("pendingRemoteDescriptionHash");

        OffsetDateTime now = now();
        mcpToolDefinitionMapper.updateMcpToolAcceptDrift(
                toolId,
                newDescription,
                pendingRemoteSchema.toString(),
                config.toString(),
                STATUS_DISABLED,
                now
        );
        row.setDescription(newDescription);
        row.setInputSchemaJson(pendingRemoteSchema.toString());
        row.setConfigJson(config.toString());
        row.setStatus(STATUS_DISABLED);
        row.setUpdatedAt(now);
        return viewMapper.toToolView(row);
    }

    private McpToolDefinitionRow requireMcpToolForUpdate(Long toolId) {
        McpToolDefinitionRow row = mcpToolDefinitionMapper.selectVisibleByIdForUpdate(toolId);
        if (row == null) {
            throw new BusinessException(ErrorCode.TOOL_NOT_FOUND);
        }
        if (!MCP_TYPE.equals(row.getType())) {
            throw new BusinessException(ErrorCode.MCP_TOOL_NOT_MCP);
        }
        return row;
    }

    private ObjectNode readConfig(String configJson) {
        JsonNode node = readJsonOrNull(configJson);
        return node != null && node.isObject()
                ? (ObjectNode) node
                : objectMapper.createObjectNode();
    }

    private JsonNode readJsonOrNull(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            return objectMapper.readTree(json);
        } catch (Exception exception) {
            return null;
        }
    }

    private static String textOrNull(JsonNode node, String field) {
        if (node == null || !node.has(field)) {
            return null;
        }
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.textValue() : null;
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

    private OffsetDateTime now() {
        return OffsetDateTime.now(clock);
    }
}
