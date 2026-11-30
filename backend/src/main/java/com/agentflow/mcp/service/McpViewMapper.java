package com.agentflow.mcp.service;

import com.agentflow.mcp.dto.McpServerView;
import com.agentflow.mcp.dto.McpToolCountsView;
import com.agentflow.mcp.dto.McpToolView;
import com.agentflow.mcp.model.McpServer;
import com.agentflow.mcp.model.McpToolDefinitionRow;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Objects;
import org.springframework.stereotype.Component;

/**
 * Projects persistence rows into the safe ADMIN-facing MCP DTOs. It deliberately never exposes the
 * persisted {@code secretRef} value; only the {@code hasSecretRef} existence flag is derived.
 */
@Component
public class McpViewMapper {

    private static final String API_KEY_HEADER = "API_KEY_HEADER";

    private final ObjectMapper objectMapper;

    public McpViewMapper(ObjectMapper objectMapper) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    public McpServerView toServerView(McpServer server, McpToolCountsView counts) {
        Objects.requireNonNull(server, "server must not be null");
        String secretRef = server.getSecretRef();
        return new McpServerView(
                asString(server.getId()),
                server.getServerCode(),
                server.getName(),
                server.getDescription(),
                server.getTransportType(),
                server.getEndpointUrl(),
                server.getAuthType(),
                API_KEY_HEADER.equals(server.getAuthType()) ? server.getAuthHeaderName() : null,
                secretRef != null && !secretRef.isBlank(),
                server.getTimeoutMs() == null ? 0 : server.getTimeoutMs(),
                server.getMaxTools() == null ? 0 : server.getMaxTools(),
                server.getStatus(),
                server.getLastSyncedAt(),
                server.getLastSyncStatus(),
                server.getLastSyncError(),
                server.getCreatedAt(),
                server.getUpdatedAt(),
                counts == null ? McpToolCountsView.empty() : counts
        );
    }

    public McpToolView toToolView(McpToolDefinitionRow row) {
        Objects.requireNonNull(row, "row must not be null");
        JsonNode config = readConfigOrEmpty(row.getConfigJson());
        JsonNode pendingRemoteSchema = config.get("pendingRemoteSchema");
        if (pendingRemoteSchema != null && pendingRemoteSchema.isNull()) {
            pendingRemoteSchema = null;
        }
        return new McpToolView(
                asString(row.getId()),
                asString(row.getMcpServerId()),
                row.getToolCode(),
                row.getName(),
                row.getDescription(),
                row.getType(),
                textOrNull(config, "remoteToolName"),
                row.getStatus(),
                config.path("readonly").asBoolean(false),
                config.path("schemaDrifted").asBoolean(false),
                config.path("remoteMissing").asBoolean(false),
                textOrNull(config, "implementationVersion"),
                textOrNull(config, "remoteSchemaHash"),
                textOrNull(config, "pendingRemoteSchemaHash"),
                readJsonOrNull(row.getInputSchemaJson()),
                pendingRemoteSchema,
                textOrNull(config, "pendingRemoteDescription"),
                row.getTimeoutMs() == null ? 0 : row.getTimeoutMs(),
                row.getRetryCount() == null ? 0 : row.getRetryCount(),
                parseDateTime(textOrNull(config, "lastSyncedAt")),
                row.getCreatedAt(),
                row.getUpdatedAt()
        );
    }

    public ObjectNode readConfigOrEmpty(String configJson) {
        JsonNode node = readJsonOrNull(configJson);
        if (node != null && node.isObject()) {
            return (ObjectNode) node;
        }
        return objectMapper.createObjectNode();
    }

    public JsonNode readJsonOrNull(String json) {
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

    private static OffsetDateTime parseDateTime(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(value);
        } catch (DateTimeParseException exception) {
            return null;
        }
    }

    private static String asString(Long value) {
        return value == null ? null : String.valueOf(value);
    }
}
