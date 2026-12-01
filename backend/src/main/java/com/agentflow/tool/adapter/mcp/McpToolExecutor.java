package com.agentflow.tool.adapter.mcp;

import com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot.ToolSnapshot;
import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.infra.mcp.McpEndpointAuth;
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
import java.util.Locale;
import java.util.Objects;
import org.springframework.stereotype.Component;

/** Runtime adapter that hard-validates an MCP snapshot target and executes {@code tools/call}. */
@Component
public class McpToolExecutor {

    private final McpServerMapper mcpServerMapper;
    private final McpToolCallClient mcpToolCallClient;
    private final McpToolResultNormalizer resultNormalizer;
    private final McpToolSchemaValidator schemaValidator;
    private final McpSecretResolver secretResolver;

    public McpToolExecutor(
            McpServerMapper mcpServerMapper,
            McpToolCallClient mcpToolCallClient,
            McpToolResultNormalizer resultNormalizer,
            McpToolSchemaValidator schemaValidator,
            McpSecretResolver secretResolver
    ) {
        this.mcpServerMapper = Objects.requireNonNull(mcpServerMapper, "mcpServerMapper must not be null");
        this.mcpToolCallClient = Objects.requireNonNull(
                mcpToolCallClient,
                "mcpToolCallClient must not be null"
        );
        this.resultNormalizer = Objects.requireNonNull(
                resultNormalizer,
                "resultNormalizer must not be null"
        );
        this.schemaValidator = Objects.requireNonNull(schemaValidator, "schemaValidator must not be null");
        this.secretResolver = Objects.requireNonNull(secretResolver, "secretResolver must not be null");
    }

    public McpExecutionTarget validateAndResolveTarget(
            ToolDefinition current,
            ToolSnapshot frozen
    ) {
        if (current == null || frozen == null
                || !"MCP".equals(current.type())
                || !"MCP".equals(frozen.effectiveToolType())) {
            throw definitionChanged();
        }
        if (current.mcpServerId() == null || frozen.mcpServerId() == null
                || !current.mcpServerId().toString().equals(frozen.mcpServerId())) {
            throw definitionChanged();
        }

        McpServer server = mcpServerMapper.selectVisibleById(current.mcpServerId());
        if (server == null) {
            throw new BusinessException(ErrorCode.MCP_SERVER_NOT_FOUND);
        }
        if (!"ACTIVE".equals(server.getStatus())) {
            throw new BusinessException(ErrorCode.MCP_SERVER_DISABLED);
        }
        if (!"STREAMABLE_HTTP".equals(server.getTransportType())) {
            throw definitionChanged();
        }
        if (frozen.mcpServerCode() == null || !server.getServerCode().equals(frozen.mcpServerCode())) {
            throw definitionChanged();
        }

        JsonNode config = current.config();
        if (config == null || !config.isObject()) {
            throw definitionChanged();
        }
        if (config.path("schemaDrifted").asBoolean(false)) {
            throw new BusinessException(ErrorCode.MCP_TOOL_SCHEMA_DRIFT);
        }

        boolean readonly = config.path("readonly").asBoolean(false);
        boolean remoteMissing = config.path("remoteMissing").asBoolean(false);
        String remoteToolName = text(config, "remoteToolName");
        String implementationVersion = text(config, "implementationVersion");
        if (!readonly
                || remoteMissing
                || current.retryCount() != 0
                || current.requiresConfirmation()
                || remoteToolName == null
                || remoteToolName.isBlank()
                || implementationVersion == null
                || implementationVersion.isBlank()) {
            throw definitionChanged();
        }
        if (!current.toolCode().equals(frozen.toolCode())) {
            throw definitionChanged();
        }
        if (current.timeoutMs() <= 0 || frozen.timeoutMs() <= 0
                || server.getTimeoutMs() == null || server.getTimeoutMs() <= 0) {
            throw definitionChanged();
        }
        if (!implementationVersion.equals(frozen.implementationVersion())) {
            throw definitionChanged();
        }
        if (current.inputSchema() == null || !current.inputSchema().isObject()
                || !ToolSchemaFingerprint.sha256(frozen.inputSchema()).equals(frozen.inputSchemaHash())
                || !ToolSchemaFingerprint.sha256(current.inputSchema()).equals(frozen.inputSchemaHash())
                || schemaValidator.findViolation(current.inputSchema()).isPresent()
                || schemaValidator.findViolation(frozen.inputSchema()).isPresent()) {
            throw definitionChanged();
        }

        int effectiveTimeoutMs = Math.min(
                Math.min(frozen.timeoutMs(), current.timeoutMs()),
                server.getTimeoutMs()
        );
        return new McpExecutionTarget(server, remoteToolName, effectiveTimeoutMs);
    }

    public BuiltinToolHandler.HandlerResult execute(
            ToolDefinition frozenTool,
            McpExecutionTarget target,
            JsonNode arguments,
            int remainingTimeoutMs,
            Runnable boundaryCheck
    ) {
        McpServer server = target.server();
        McpEndpointAuth auth = new McpEndpointAuth(
                server.getAuthType(),
                server.getAuthHeaderName(),
                server.getSecretRef()
        );
        try {
            McpToolCallResponse response = mcpToolCallClient.callTool(
                    server.getEndpointUrl(),
                    auth,
                    target.remoteToolName(),
                    arguments,
                    remainingTimeoutMs,
                    boundaryCheck
            );
            String resolvedSecret = resolveSecretForScrubbing(server);
            return resultNormalizer.normalize(
                    frozenTool.toolCode(),
                    response,
                    server.getEndpointUrl(),
                    resolvedSecret
            );
        } catch (McpToolTimeoutException exception) {
            throw new ToolTaskExecutionException("TOOL_TIMEOUT", "MCP tool call timed out");
        }
    }

    private String resolveSecretForScrubbing(McpServer server) {
        String authType = server.getAuthType();
        if (authType == null || "NONE".equals(authType.trim().toUpperCase(Locale.ROOT))) {
            return null;
        }
        try {
            return secretResolver.resolveRequired(server.getSecretRef());
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.textValue() : null;
    }

    private static BusinessException definitionChanged() {
        return new BusinessException(ErrorCode.TOOL_DEFINITION_CHANGED);
    }

    public record McpExecutionTarget(
            McpServer server,
            String remoteToolName,
            int effectiveToolAndServerTimeoutMs
    ) {
        public McpExecutionTarget {
            Objects.requireNonNull(server, "server must not be null");
            Objects.requireNonNull(remoteToolName, "remoteToolName must not be null");
            if (effectiveToolAndServerTimeoutMs <= 0) {
                throw new IllegalArgumentException("effective timeout must be positive");
            }
        }
    }
}
