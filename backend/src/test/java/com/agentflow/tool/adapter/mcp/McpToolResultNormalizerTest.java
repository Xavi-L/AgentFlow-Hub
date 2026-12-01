package com.agentflow.tool.adapter.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.agentflow.agent.trace.TracePayloadProperties;
import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.infra.mcp.McpToolCallResponse;
import com.agentflow.tool.BuiltinToolHandler;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class McpToolResultNormalizerTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final TracePayloadProperties properties = new TracePayloadProperties();
    private final McpToolResultNormalizer normalizer =
            new McpToolResultNormalizer(objectMapper, properties);

    @Test
    void shouldPreferStructuredContent() {
        ObjectNode structured = objectMapper.createObjectNode().put("status", "HEALTHY");
        ArrayNode content = objectMapper.createArrayNode()
                .add(objectMapper.createObjectNode()
                        .put("type", "text")
                        .put("text", "{\"status\":\"IGNORED\"}"));

        BuiltinToolHandler.HandlerResult result = normalizer.normalize(
                "payment.channel.status",
                new McpToolCallResponse(false, content, structured),
                null,
                null
        );

        assertThat(result.data().get("status").asText()).isEqualTo("HEALTHY");
        assertThat(result.summary()).isEqualTo("MCP tool payment.channel.status succeeded");
    }

    @Test
    void shouldParseSingleJsonTextContentObject() {
        ArrayNode content = objectMapper.createArrayNode()
                .add(objectMapper.createObjectNode()
                        .put("type", "text")
                        .put("text", "{\"orderNo\":\"o-1\",\"riskLevel\":\"LOW\"}"));

        BuiltinToolHandler.HandlerResult result = normalizer.normalize(
                "merchant.risk.query",
                new McpToolCallResponse(false, content, null),
                null,
                null
        );

        assertThat(result.data().get("orderNo").asText()).isEqualTo("o-1");
        assertThat(result.data().get("riskLevel").asText()).isEqualTo("LOW");
    }

    @Test
    void shouldJoinPlainTextContent() {
        ArrayNode content = objectMapper.createArrayNode()
                .add(objectMapper.createObjectNode().put("type", "text").put("text", "hello"))
                .add(objectMapper.createObjectNode().put("type", "text").put("text", "world"));

        BuiltinToolHandler.HandlerResult result = normalizer.normalize(
                "tool",
                new McpToolCallResponse(false, content, null),
                null,
                null
        );

        assertThat(result.data().get("text").asText()).isEqualTo("hello\nworld");
        assertThat(result.data().has("items")).isFalse();
    }

    @Test
    void shouldOmitNonTextContentWithSafePlaceholder() {
        ArrayNode content = objectMapper.createArrayNode()
                .add(objectMapper.createObjectNode().put("type", "text").put("text", "hi"))
                .add(objectMapper.createObjectNode()
                        .put("type", "image")
                        .put("data", "base64-payload"));

        BuiltinToolHandler.HandlerResult result = normalizer.normalize(
                "tool",
                new McpToolCallResponse(false, content, null),
                null,
                null
        );

        assertThat(result.data().get("text").asText()).isEqualTo("hi");
        JsonNode items = result.data().get("items");
        assertThat(items).hasSize(1);
        assertThat(items.get(0).get("type").asText()).isEqualTo("image");
        assertThat(items.get(0).get("omitted").asBoolean()).isTrue();
        assertThat(result.data().toString()).doesNotContain("base64-payload");
    }

    @Test
    void shouldRejectErrorResponse() {
        ArrayNode content = objectMapper.createArrayNode()
                .add(objectMapper.createObjectNode().put("type", "text").put("text", "boom"));

        assertThatThrownBy(() -> normalizer.normalize(
                "tool",
                new McpToolCallResponse(true, content, null),
                null,
                null
        )).isInstanceOfSatisfying(BusinessException.class, exception -> {
            assertThat(exception.getErrorCode()).isEqualTo(ErrorCode.MCP_TOOL_EXECUTION_FAILED);
            assertThat(exception.getMessage()).isEqualTo("MCP tool reported an execution error");
        });
    }

    @Test
    void shouldRejectEmptyResponse() {
        assertThatThrownBy(() -> normalizer.normalize("tool", null, null, null))
                .isInstanceOfSatisfying(BusinessException.class, exception -> {
                    assertThat(exception.getErrorCode()).isEqualTo(ErrorCode.MCP_PROTOCOL_ERROR);
                    assertThat(exception.getMessage()).isEqualTo("MCP tool response is empty");
                });
    }

    @Test
    void shouldRedactSensitiveKeysEndpointsAndCredentials() {
        ObjectNode structured = objectMapper.createObjectNode();
        structured.put("apiKey", "key-value");
        structured.put("endpoint", "https://mcp.example.com/mcp");
        structured.put("Authorization", "Bearer abc.def.ghi");
        structured.put(
                "note",
                "call Bearer abc.def.ghi with api_key=supersecret password=hunter2"
        );
        structured.put("jwt", "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.c2lnbmF0dXJl");
        structured.put("sk", "sk-1234567890123456");
        ObjectNode nested = structured.putObject("nested");
        nested.put("password", "p@ss");
        nested.put("message", "endpoint https://mcp.example.com/mcp and secret p@ss");

        BuiltinToolHandler.HandlerResult result = normalizer.normalize(
                "tool",
                new McpToolCallResponse(false, null, structured),
                "https://mcp.example.com/mcp",
                "p@ss"
        );

        JsonNode data = result.data();
        assertThat(data.get("apiKey").asText()).isEqualTo("[REDACTED]");
        assertThat(data.get("endpoint").asText()).isEqualTo("[REDACTED]");
        assertThat(data.get("Authorization").asText()).isEqualTo("[REDACTED]");
        assertThat(data.get("nested").get("password").asText()).isEqualTo("[REDACTED]");

        List<String> texts = new ArrayList<>();
        collectText(data, texts);
        assertThat(texts)
                .noneMatch(text -> text.contains("key-value"))
                .noneMatch(text -> text.contains("supersecret"))
                .noneMatch(text -> text.contains("hunter2"))
                .noneMatch(text -> text.contains("abc.def.ghi"))
                .noneMatch(text -> text.contains("eyJ"))
                .noneMatch(text -> text.contains("sk-1234567890123456"))
                .noneMatch(text -> text.contains("mcp.example.com"))
                .noneMatch(text -> text.contains("p@ss"));
    }

    @Test
    void shouldTruncateOversizedPayload() {
        ObjectNode structured = objectMapper.createObjectNode();
        structured.put("diagnosticDump", "D".repeat(40000));

        BuiltinToolHandler.HandlerResult result = normalizer.normalize(
                "tool",
                new McpToolCallResponse(false, null, structured),
                null,
                null
        );

        JsonNode data = result.data();
        assertThat(data.get("truncated").asBoolean()).isTrue();
        assertThat(data.get("originalBytes").asInt()).isGreaterThan(32 * 1024);
        assertThat(data.get("excerpt").asText().getBytes(StandardCharsets.UTF_8).length)
                .isLessThanOrEqualTo(8192);
        assertThat(result.summary()).contains("(result truncated)");
    }

    @Test
    void shouldTruncateMultibyteUtf8WithoutSplittingCodePoints() {
        ObjectNode structured = objectMapper.createObjectNode();
        structured.put("diagnosticDump", "中".repeat(20000));

        BuiltinToolHandler.HandlerResult result = normalizer.normalize(
                "tool",
                new McpToolCallResponse(false, null, structured),
                null,
                null
        );

        String excerpt = result.data().get("excerpt").asText();
        assertThat(excerpt.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(8192);
        assertThat(excerpt).doesNotContain("\uFFFD");
        assertThat(excerpt.codePoints().allMatch(codePoint -> codePoint == '中' || codePoint < 128))
                .isTrue();
    }

    @Test
    void shouldOmitResourceContentWithSafePlaceholder() {
        ArrayNode content = objectMapper.createArrayNode()
                .add(objectMapper.createObjectNode().put("type", "text").put("text", "hi"))
                .add(objectMapper.createObjectNode()
                        .put("type", "resource")
                        .put("resource", "file:///secret/path"));

        BuiltinToolHandler.HandlerResult result = normalizer.normalize(
                "tool",
                new McpToolCallResponse(false, content, null),
                null,
                null
        );

        JsonNode items = result.data().get("items");
        assertThat(items).hasSize(1);
        assertThat(items.get(0).get("type").asText()).isEqualTo("resource");
        assertThat(items.get(0).get("omitted").asBoolean()).isTrue();
        assertThat(result.data().toString())
                .doesNotContain("file:///secret/path")
                .doesNotContain("secret");
    }

    @Test
    void shouldRecursivelyRedactSensitiveKeysEmbeddedCredentialsAndEchoedValues() {
        String endpoint = "https://mcp.example.com/mcp";
        String secretToScrub = "p@ss-value";
        ObjectNode structured = objectMapper.createObjectNode();
        structured.put("authorization", "Bearer abc.def.ghi");
        structured.put("apiKey", "key-value");
        structured.put("secret", "secret-value");
        structured.put("endpointUrl", endpoint);
        structured.put("secretRef", "agentflow.mcp.secrets.demo");
        structured.put("authHeaderName", "X-Api-Key");
        structured.put("password", "hunter2");
        structured.put("note", "line one safe\napi_key=supersecret\nline three safe");
        structured.put(
                "embeddedJson",
                "{\"password\":\"hunter2\",\"apiKey\":\"key-value\",\"keep\":\"visible\"}"
        );
        structured.put("echoed", "endpoint " + endpoint + " secret " + secretToScrub + " done");
        ArrayNode nested = structured.putArray("nested");
        nested.addObject().put("clientSecret", "client-secret-value");
        nested.addObject().put("accessToken", "access-token-value");

        BuiltinToolHandler.HandlerResult result = normalizer.normalize(
                "tool",
                new McpToolCallResponse(false, null, structured),
                endpoint,
                secretToScrub
        );

        JsonNode data = result.data();
        assertThat(data.get("authorization").asText()).isEqualTo("[REDACTED]");
        assertThat(data.get("apiKey").asText()).isEqualTo("[REDACTED]");
        assertThat(data.get("secret").asText()).isEqualTo("[REDACTED]");
        assertThat(data.get("endpointUrl").asText()).isEqualTo("[REDACTED]");
        assertThat(data.get("secretRef").asText()).isEqualTo("[REDACTED]");
        assertThat(data.get("authHeaderName").asText()).isEqualTo("[REDACTED]");
        assertThat(data.get("password").asText()).isEqualTo("[REDACTED]");
        assertThat(data.get("nested").get(0).get("clientSecret").asText())
                .isEqualTo("[REDACTED]");
        assertThat(data.get("nested").get(1).get("accessToken").asText())
                .isEqualTo("[REDACTED]");

        String note = data.get("note").asText();
        assertThat(note).contains("line one safe").contains("line three safe");
        assertThat(note).doesNotContain("supersecret");
        String embedded = data.get("embeddedJson").asText();
        assertThat(embedded).contains("\"keep\":\"visible\"");
        assertThat(embedded).doesNotContain("hunter2").doesNotContain("key-value");

        List<String> texts = new ArrayList<>();
        collectText(data, texts);
        assertThat(texts)
                .noneMatch(text -> text.contains("key-value"))
                .noneMatch(text -> text.contains("secret-value"))
                .noneMatch(text -> text.contains("hunter2"))
                .noneMatch(text -> text.contains("supersecret"))
                .noneMatch(text -> text.contains("abc.def.ghi"))
                .noneMatch(text -> text.contains("client-secret-value"))
                .noneMatch(text -> text.contains("access-token-value"))
                .noneMatch(text -> text.contains("mcp.example.com"))
                .noneMatch(text -> text.contains("p@ss-value"));
    }

    @Test
    void shouldTruncateBelowConfiguredToolMaxBytesWithoutSplittingMultibyteCodePoints() {
        properties.setToolMaxBytes(16384);
        ObjectNode structured = objectMapper.createObjectNode();
        structured.put("diagnosticDump", "中".repeat(20000));

        BuiltinToolHandler.HandlerResult result = normalizer.normalize(
                "tool",
                new McpToolCallResponse(false, null, structured),
                null,
                null
        );

        JsonNode data = result.data();
        assertThat(data.get("truncated").asBoolean()).isTrue();
        assertThat(data.get("originalBytes").asInt()).isGreaterThan(16384);
        String excerpt = data.get("excerpt").asText();
        assertThat(excerpt.getBytes(StandardCharsets.UTF_8).length).isLessThanOrEqualTo(8192);
        assertThat(excerpt).doesNotContain("\uFFFD");
        assertThat(excerpt.codePoints().allMatch(codePoint -> codePoint == '中' || codePoint < 128))
                .isTrue();
        assertThat(data.toString().getBytes(StandardCharsets.UTF_8).length)
                .isLessThan(properties.getToolMaxBytes());
    }

    private static void collectText(JsonNode node, List<String> out) {
        if (node == null) {
            return;
        }
        if (node.isTextual()) {
            out.add(node.textValue());
            return;
        }
        if (node.isObject() || node.isArray()) {
            node.forEach(child -> collectText(child, out));
        }
    }
}
