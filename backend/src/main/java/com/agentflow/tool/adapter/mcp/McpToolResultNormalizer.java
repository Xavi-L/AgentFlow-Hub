package com.agentflow.tool.adapter.mcp;

import com.agentflow.agent.trace.TracePayloadProperties;
import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.infra.mcp.McpToolCallResponse;
import com.agentflow.tool.BuiltinToolHandler;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * Turns an untrusted MCP {@code tools/call} result into a bounded, redacted, text-safe observation.
 * Remote text never becomes executable structure and no endpoint or credential survives.
 */
@Component
public class McpToolResultNormalizer {

    static final String REDACTED = "[REDACTED]";
    static final int MAX_SUMMARY_BYTES = 1024;
    static final int MAX_EXCERPT_BYTES = 8192;
    static final int DEFAULT_MAX_DATA_BYTES = 32 * 1024;

    private static final Set<String> SENSITIVE_KEYS = Set.of(
            "authorization",
            "proxyauthorization",
            "cookie",
            "setcookie",
            "apikey",
            "xapikey",
            "password",
            "secret",
            "secretref",
            "clientsecret",
            "accesstoken",
            "refreshtoken",
            "credentials",
            "endpoint",
            "endpointurl",
            "baseurl",
            "jdbcurl",
            "connectionstring",
            "headers",
            "authheadername",
            "runtimeconfig",
            "chainofthought",
            "cot",
            "reasoning",
            "reasoningcontent",
            "reasoningdetails",
            "analysis",
            "analysiscontent",
            "analysisdetails",
            "thought",
            "thoughts",
            "thinking"
    );

    private static final Pattern CREDENTIAL_ASSIGNMENT = Pattern.compile(
            "(?im)\\b(?:authorization|proxy[-_ ]authorization|cookie|set[-_ ]cookie|"
                    + "api[-_ ]?key|x[-_ ]api[-_ ]key|password|secret|client[-_ ]secret|"
                    + "access[-_ ]token|refresh[-_ ]token)\\b[\\\"']?\\s*[:=][^\\r\\n]*"
    );
    private static final Pattern BEARER = Pattern.compile(
            "(?i)\\bBearer\\s+[A-Za-z0-9._~+/=-]+"
    );
    private static final Pattern SECRET_KEY = Pattern.compile("\\bsk-[A-Za-z0-9_-]{12,}");
    private static final Pattern JWT = Pattern.compile(
            "\\beyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+"
    );

    private final ObjectMapper objectMapper;
    private final TracePayloadProperties properties;

    public McpToolResultNormalizer(ObjectMapper objectMapper) {
        this(objectMapper, new TracePayloadProperties());
    }

    @Autowired
    public McpToolResultNormalizer(ObjectMapper objectMapper, TracePayloadProperties properties) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
    }

    public BuiltinToolHandler.HandlerResult normalize(
            String toolCode,
            McpToolCallResponse response,
            String endpointUrlToScrub,
            String secretToScrub
    ) {
        if (response == null) {
            throw new BusinessException(
                    ErrorCode.MCP_PROTOCOL_ERROR,
                    "MCP tool response is empty"
            );
        }
        if (response.isError()) {
            throw new BusinessException(
                    ErrorCode.MCP_TOOL_EXECUTION_FAILED,
                    "MCP tool reported an execution error"
            );
        }

        ObjectNode extracted = extractData(response);
        JsonNode sanitized = sanitize(extracted, endpointUrlToScrub, secretToScrub);
        int maxDataBytes = maxDataBytes();
        byte[] serialized = serialize(sanitized);
        boolean truncated = serialized.length > maxDataBytes;
        JsonNode safeData;
        if (truncated) {
            ObjectNode replacement = objectMapper.createObjectNode();
            replacement.put("truncated", true);
            replacement.put("originalBytes", serialized.length);
            replacement.put(
                    "excerpt",
                    truncateUtf8(new String(serialized, StandardCharsets.UTF_8), MAX_EXCERPT_BYTES)
            );
            safeData = replacement;
        } else {
            safeData = sanitized;
        }

        String summary = "MCP tool " + toolCode + " succeeded"
                + (truncated ? " (result truncated)" : "");
        return new BuiltinToolHandler.HandlerResult(
                truncateUtf8(summary, MAX_SUMMARY_BYTES),
                safeData
        );
    }

    private ObjectNode extractData(McpToolCallResponse response) {
        JsonNode structured = response.structuredContent();
        if (structured != null && structured.isObject()) {
            return ((ObjectNode) structured).deepCopy();
        }

        JsonNode content = response.content();
        if (content == null || !content.isArray()) {
            throw new BusinessException(
                    ErrorCode.MCP_PROTOCOL_ERROR,
                    "MCP tool result has no usable content"
            );
        }

        List<String> texts = new ArrayList<>();
        ArrayNode nonText = objectMapper.createArrayNode();
        for (JsonNode item : content) {
            if (item != null
                    && item.isObject()
                    && "text".equals(item.path("type").asText())
                    && item.path("text").isTextual()) {
                texts.add(item.path("text").textValue());
                continue;
            }
            ObjectNode placeholder = objectMapper.createObjectNode();
            String itemType = item != null && item.isObject()
                    ? item.path("type").asText()
                    : "unknown";
            placeholder.put("type", itemType);
            placeholder.put("omitted", true);
            nonText.add(placeholder);
        }

        if (texts.size() == 1 && nonText.isEmpty()) {
            JsonNode parsed = tryParseObject(texts.getFirst());
            if (parsed != null) {
                return ((ObjectNode) parsed).deepCopy();
            }
        }

        ObjectNode result = objectMapper.createObjectNode();
        result.put("text", String.join("\n", texts));
        if (!nonText.isEmpty()) {
            result.set("items", nonText);
        }
        return result;
    }

    private JsonNode tryParseObject(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        try {
            JsonNode parsed = objectMapper.readTree(text);
            return parsed != null && parsed.isObject() ? parsed : null;
        } catch (JsonProcessingException ignored) {
            return null;
        }
    }

    private JsonNode sanitize(JsonNode value, String endpointUrl, String secret) {
        if (value == null || value.isNull()) {
            return objectMapper.nullNode();
        }
        if (value.isObject()) {
            ObjectNode result = objectMapper.createObjectNode();
            for (Map.Entry<String, JsonNode> field : value.properties()) {
                if (isSensitiveKey(field.getKey())) {
                    result.set(field.getKey(), TextNode.valueOf(REDACTED));
                } else {
                    result.set(field.getKey(), sanitize(field.getValue(), endpointUrl, secret));
                }
            }
            return result;
        }
        if (value.isArray()) {
            ArrayNode result = objectMapper.createArrayNode();
            value.forEach(item -> result.add(sanitize(item, endpointUrl, secret)));
            return result;
        }
        if (value.isTextual()) {
            return TextNode.valueOf(scrubText(value.textValue(), endpointUrl, secret));
        }
        return value.deepCopy();
    }

    private String scrubText(String value, String endpointUrl, String secret) {
        if (value.strip().startsWith("{") || value.strip().startsWith("[")) {
            JsonNode embedded = tryParseContainer(value);
            if (embedded != null && (embedded.isObject() || embedded.isArray())) {
                return sanitize(embedded, endpointUrl, secret).toString();
            }
        }
        String result = CREDENTIAL_ASSIGNMENT.matcher(value).replaceAll(REDACTED);
        result = BEARER.matcher(result).replaceAll(REDACTED);
        result = SECRET_KEY.matcher(result).replaceAll(REDACTED);
        result = JWT.matcher(result).replaceAll(REDACTED);
        if (endpointUrl != null && !endpointUrl.isBlank()) {
            result = result.replace(endpointUrl, REDACTED);
        }
        if (secret != null && !secret.isBlank()) {
            result = result.replace(secret, REDACTED);
        }
        return result;
    }

    private JsonNode tryParseContainer(String text) {
        try {
            JsonNode parsed = objectMapper.reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(text);
            if (parsed != null && (parsed.isObject() || parsed.isArray())) {
                return parsed;
            }
            return null;
        } catch (IOException ignored) {
            return null;
        }
    }

    private int maxDataBytes() {
        return Math.min(
                DEFAULT_MAX_DATA_BYTES,
                Math.max(4096, properties.getToolMaxBytes() - 8192)
        );
    }

    private byte[] serialize(JsonNode value) {
        try {
            return objectMapper.writeValueAsBytes(value);
        } catch (JsonProcessingException exception) {
            throw new BusinessException(
                    ErrorCode.MCP_TOOL_EXECUTION_FAILED,
                    "MCP tool result could not be serialized"
            );
        }
    }

    private static boolean isSensitiveKey(String fieldName) {
        return SENSITIVE_KEYS.contains(normalizeKey(fieldName));
    }

    private static String normalizeKey(String fieldName) {
        return fieldName.toLowerCase(Locale.ROOT).replace("-", "").replace("_", "");
    }

    static String truncateUtf8(String value, int maxBytes) {
        if (value == null) {
            return null;
        }
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        if (bytes.length <= maxBytes) {
            return value;
        }
        StringBuilder builder = new StringBuilder();
        int used = 0;
        int index = 0;
        while (index < value.length()) {
            int codePoint = value.codePointAt(index);
            String chunk = new String(Character.toChars(codePoint));
            int chunkBytes = chunk.getBytes(StandardCharsets.UTF_8).length;
            if (used + chunkBytes > maxBytes) {
                break;
            }
            builder.appendCodePoint(codePoint);
            used += chunkBytes;
            index += Character.charCount(codePoint);
        }
        return builder.toString();
    }
}
