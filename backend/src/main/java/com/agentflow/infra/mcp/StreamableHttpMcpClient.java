package com.agentflow.infra.mcp;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

/**
 * Synchronous Streamable HTTP MCP client used for {@code initialize}, {@code tools/list} and
 * {@code tools/call}.
 *
 * <p>Every outbound request re-runs {@link McpEndpointValidator#validate(String)} so a DNS
 * rebinding between handshake and listing cannot point the connection at an unchecked address.
 * Response bodies are read through a hard byte ceiling, redirects are never followed, and neither
 * endpoint URLs nor resolved credentials ever appear in exception messages.
 */
public class StreamableHttpMcpClient {

    static final String PROTOCOL_VERSION = "2025-03-26";
    static final int MAX_PAGES = 20;
    static final int MAX_COLLECTED_TOOLS = 200;

    private final McpProperties properties;
    private final McpEndpointValidator endpointValidator;
    private final McpSecretResolver secretResolver;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;

    public StreamableHttpMcpClient(
            McpProperties properties,
            McpEndpointValidator endpointValidator,
            McpSecretResolver secretResolver,
            ObjectMapper objectMapper,
            HttpClient httpClient
    ) {
        this.properties = Objects.requireNonNull(properties, "properties must not be null");
        this.endpointValidator =
                Objects.requireNonNull(endpointValidator, "endpointValidator must not be null");
        this.secretResolver =
                Objects.requireNonNull(secretResolver, "secretResolver must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.httpClient = Objects.requireNonNull(httpClient, "httpClient must not be null");
    }

    public List<McpRemoteTool> listTools(
            String endpointUrl,
            McpEndpointAuth auth,
            int timeoutMs,
            int maxTools
    ) {
        if (timeoutMs <= 0) {
            throw unreachable();
        }
        Instant deadline = Instant.now().plusMillis(timeoutMs);
        AuthHeader authHeader = resolveAuthHeader(auth, Mode.LIST);

        String sessionId = initialize(endpointUrl, deadline, authHeader, Mode.LIST, null);
        sendInitialized(endpointUrl, deadline, authHeader, sessionId, Mode.LIST, null);
        return listToolPages(endpointUrl, deadline, authHeader, sessionId, MAX_COLLECTED_TOOLS);
    }

    public McpToolCallResponse callTool(
            String endpointUrl,
            McpEndpointAuth auth,
            String remoteToolName,
            JsonNode arguments,
            int timeoutMs,
            Runnable boundaryCheck
    ) {
        if (remoteToolName == null || remoteToolName.isBlank()) {
            throw new BusinessException(
                    ErrorCode.MCP_TOOL_EXECUTION_FAILED,
                    "MCP remote tool name is invalid"
            );
        }
        runBoundary(boundaryCheck);
        if (timeoutMs <= 0) {
            throw new McpToolTimeoutException("MCP tool call timed out");
        }
        Instant deadline = Instant.now().plusMillis(timeoutMs);
        AuthHeader authHeader = resolveAuthHeader(auth, Mode.CALL);

        String sessionId = initialize(endpointUrl, deadline, authHeader, Mode.CALL, boundaryCheck);
        runBoundary(boundaryCheck);
        sendInitialized(endpointUrl, deadline, authHeader, sessionId, Mode.CALL, boundaryCheck);
        runBoundary(boundaryCheck);

        URI uri = validateEndpoint(endpointUrl);
        HttpRequest request = buildRequest(
                uri,
                buildToolCallBody(remoteToolName, arguments),
                deadline,
                authHeader,
                sessionId,
                Mode.CALL,
                boundaryCheck
        );
        HttpResponse<InputStream> response = send(request, deadline, Mode.CALL, boundaryCheck);
        String contentType = response.headers().firstValue("Content-Type").orElse("");
        byte[] body = readBounded(response.body(), boundaryCheck);
        JsonNode node = parseResponse(body, contentType, "call-1");
        return parseToolCallResult(node);
    }

    private String initialize(
            String endpointUrl,
            Instant deadline,
            AuthHeader authHeader,
            Mode mode,
            Runnable boundaryCheck
    ) {
        URI uri = validateEndpoint(endpointUrl);
        HttpRequest request = buildRequest(
                uri,
                buildInitializeBody(),
                deadline,
                authHeader,
                null,
                mode,
                boundaryCheck
        );
        HttpResponse<InputStream> response = send(request, deadline, mode, boundaryCheck);

        String sessionId = response.headers()
                .firstValue("Mcp-Session-Id")
                .filter(value -> !value.isBlank())
                .orElse(null);
        String contentType = response.headers().firstValue("Content-Type").orElse("");
        byte[] body = readBounded(response.body(), boundaryCheck);
        JsonNode node = parseResponse(body, contentType, "init-1");
        requireInitializeResult(node);
        return sessionId;
    }

    private void sendInitialized(
            String endpointUrl,
            Instant deadline,
            AuthHeader authHeader,
            String sessionId,
            Mode mode,
            Runnable boundaryCheck
    ) {
        URI uri = validateEndpoint(endpointUrl);
        HttpRequest request = buildRequest(
                uri,
                buildInitializedBody(),
                deadline,
                authHeader,
                sessionId,
                mode,
                boundaryCheck
        );
        HttpResponse<InputStream> response = send(request, deadline, mode, boundaryCheck);
        if (response.body() != null) {
            readBounded(response.body(), boundaryCheck);
        }
    }

    private List<McpRemoteTool> listToolPages(
            String endpointUrl,
            Instant deadline,
            AuthHeader authHeader,
            String sessionId,
            int toolLimit
    ) {
        List<McpRemoteTool> tools = new ArrayList<>();
        Set<String> seenCursors = new HashSet<>();
        String cursor = null;
        int page = 1;

        while (true) {
            if (page > MAX_PAGES) {
                throw protocol("MCP server exceeded the maximum number of tool pages");
            }
            URI uri = validateEndpoint(endpointUrl);
            HttpRequest request = buildRequest(
                    uri,
                    buildToolsListBody(page, cursor),
                    deadline,
                    authHeader,
                    sessionId,
                    Mode.LIST,
                    null
            );
            HttpResponse<InputStream> response = send(request, deadline, Mode.LIST, null);
            String contentType = response.headers().firstValue("Content-Type").orElse("");
            byte[] body = readBounded(response.body(), null);
            JsonNode node = parseResponse(body, contentType, "list-" + page);
            JsonNode result = requireResultObject(node);
            JsonNode toolsNode = result.get("tools");
            if (toolsNode == null || !toolsNode.isArray()) {
                throw protocol("MCP tools/list result must contain a tools array");
            }
            for (JsonNode toolNode : toolsNode) {
                if (tools.size() >= toolLimit) {
                    throw protocol("MCP server returned more tools than allowed");
                }
                tools.add(parseTool(toolNode));
            }

            JsonNode nextCursorNode = result.get("nextCursor");
            if (nextCursorNode == null || nextCursorNode.isNull()) {
                break;
            }
            if (!nextCursorNode.isTextual()) {
                throw protocol("MCP tools/list nextCursor must be a string");
            }
            String nextCursor = nextCursorNode.textValue();
            if (nextCursor == null || nextCursor.isBlank()) {
                break;
            }
            if (!seenCursors.add(nextCursor)) {
                throw protocol("MCP tools/list repeated a cursor");
            }
            cursor = nextCursor;
            page++;
        }
        return List.copyOf(tools);
    }

    private HttpRequest buildRequest(
            URI uri,
            String body,
            Instant deadline,
            AuthHeader authHeader,
            String sessionId,
            Mode mode,
            Runnable boundaryCheck
    ) {
        Duration remaining = remaining(deadline, mode, boundaryCheck);
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(remaining)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", PROTOCOL_VERSION)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        if (sessionId != null) {
            builder.header("Mcp-Session-Id", sessionId);
        }
        if (authHeader != null) {
            builder.header(authHeader.name(), authHeader.value());
        }
        return builder.build();
    }

    private HttpResponse<InputStream> send(
            HttpRequest request,
            Instant deadline,
            Mode mode,
            Runnable boundaryCheck
    ) {
        try {
            HttpResponse<InputStream> response =
                    httpClient.send(request, HttpResponse.BodyHandlers.ofInputStream());
            int status = response.statusCode();
            if (status >= 300 && status <= 399) {
                closeQuietly(response.body());
                throw new BusinessException(
                        ErrorCode.MCP_ENDPOINT_NOT_ALLOWED,
                        "MCP endpoint redirect is not allowed"
                );
            }
            if (status == 401 || status == 403) {
                closeQuietly(response.body());
                throw new BusinessException(
                        mode == Mode.CALL ? ErrorCode.MCP_TOOL_EXECUTION_FAILED : ErrorCode.MCP_SYNC_FAILED,
                        "MCP server rejected authentication"
                );
            }
            if (status < 200 || status >= 300) {
                closeQuietly(response.body());
                throw new BusinessException(
                        mode == Mode.CALL ? ErrorCode.MCP_TOOL_EXECUTION_FAILED : ErrorCode.MCP_SYNC_FAILED,
                        "MCP server returned HTTP " + status
                );
            }
            return response;
        } catch (HttpTimeoutException exception) {
            if (mode == Mode.CALL) {
                runBoundary(boundaryCheck);
                throw new McpToolTimeoutException("MCP tool call timed out");
            }
            throw unreachable();
        } catch (IOException exception) {
            if (mode == Mode.CALL) {
                if (Thread.currentThread().isInterrupted()) {
                    runBoundary(boundaryCheck);
                    throw new BusinessException(
                            ErrorCode.MCP_SERVER_UNREACHABLE,
                            "MCP tool call was interrupted"
                    );
                }
                throw new BusinessException(
                        ErrorCode.MCP_SERVER_UNREACHABLE,
                        "MCP server is unreachable"
                );
            }
            throw unreachable();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            if (mode == Mode.CALL) {
                runBoundary(boundaryCheck);
                throw new BusinessException(
                        ErrorCode.MCP_SERVER_UNREACHABLE,
                        "MCP tool call was interrupted"
                );
            }
            throw new BusinessException(ErrorCode.MCP_SERVER_UNREACHABLE, "MCP sync was interrupted");
        }
    }

    private byte[] readBounded(InputStream stream, Runnable boundaryCheck) {
        if (stream == null) {
            throw protocol("MCP server returned an empty response");
        }
        int limit = properties.getMaxResponseBytes();
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int total = 0;
        try (InputStream input = stream) {
            int read;
            while ((read = input.read(chunk)) != -1) {
                if (boundaryCheck != null) {
                    boundaryCheck.run();
                }
                total += read;
                if (total > limit) {
                    throw new BusinessException(
                            ErrorCode.MCP_RESULT_TOO_LARGE,
                            "MCP server response exceeds the maximum allowed size"
                    );
                }
                buffer.write(chunk, 0, read);
            }
        } catch (IOException exception) {
            if (Thread.currentThread().isInterrupted()) {
                Thread.currentThread().interrupt();
                runBoundary(boundaryCheck);
            }
            throw unreachable();
        }
        return buffer.toByteArray();
    }

    private JsonNode parseResponse(byte[] body, String contentType, String expectedId) {
        String normalized = contentType == null ? "" : contentType.toLowerCase(Locale.ROOT);
        if (normalized.contains("text/event-stream")) {
            return parseSse(body, expectedId);
        }
        return parseJsonRpc(body);
    }

    private JsonNode parseJsonRpc(byte[] body) {
        JsonNode node;
        try {
            node = objectMapper.readTree(body);
        } catch (IOException exception) {
            throw protocol("MCP server returned an invalid JSON response");
        }
        requireJsonRpc(node);
        return node;
    }

    private JsonNode parseSse(byte[] body, String expectedId) {
        String text = new String(body, StandardCharsets.UTF_8);
        List<String> data = new ArrayList<>();
        JsonNode fallback = null;
        for (String rawLine : text.split("\r?\n", -1)) {
            if (rawLine.isEmpty()) {
                Candidate candidate = sseCandidate(data, expectedId);
                if (candidate != null) {
                    if (candidate.matchesId()) {
                        return candidate.node();
                    }
                    if (fallback == null) {
                        fallback = candidate.node();
                    }
                }
                data.clear();
                continue;
            }
            if (rawLine.startsWith(":")) {
                continue;
            }
            int colon = rawLine.indexOf(':');
            String field = colon < 0 ? rawLine : rawLine.substring(0, colon);
            if (!"data".equals(field)) {
                continue;
            }
            String value = colon < 0 ? "" : rawLine.substring(colon + 1);
            if (value.startsWith(" ")) {
                value = value.substring(1);
            }
            data.add(value);
        }

        Candidate trailing = sseCandidate(data, expectedId);
        if (trailing != null) {
            if (trailing.matchesId()) {
                return trailing.node();
            }
            if (fallback == null) {
                fallback = trailing.node();
            }
        }
        if (fallback != null) {
            return fallback;
        }
        throw protocol("MCP server SSE response did not contain a JSON-RPC message");
    }

    private Candidate sseCandidate(List<String> data, String expectedId) {
        if (data.isEmpty()) {
            return null;
        }
        String payload = String.join("\n", data);
        if (payload.isBlank()) {
            return null;
        }
        JsonNode node;
        try {
            node = objectMapper.readTree(payload);
        } catch (IOException exception) {
            throw protocol("MCP server SSE response contained invalid JSON");
        }
        if (node == null || !node.isObject()) {
            throw protocol("MCP server SSE response was not a JSON-RPC object");
        }
        boolean matches = matchesId(node, expectedId) || node.has("result") || node.has("error");
        if (!matches) {
            return null;
        }
        requireJsonRpc(node);
        return new Candidate(node, matchesId(node, expectedId));
    }

    private static boolean matchesId(JsonNode node, String expectedId) {
        if (expectedId == null) {
            return false;
        }
        JsonNode id = node.get("id");
        return id != null && id.isTextual() && expectedId.equals(id.textValue());
    }

    private static void requireJsonRpc(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw protocol("MCP response must be a JSON-RPC object");
        }
        JsonNode version = node.get("jsonrpc");
        if (version == null || !version.isTextual() || !"2.0".equals(version.textValue())) {
            throw protocol("MCP response must declare JSON-RPC 2.0");
        }
        JsonNode error = node.get("error");
        if (error != null && !error.isNull()) {
            throw protocol("MCP server returned a JSON-RPC error");
        }
    }

    private static JsonNode requireResultObject(JsonNode node) {
        JsonNode result = node.get("result");
        if (result == null || !result.isObject()) {
            throw protocol("MCP response result must be an object");
        }
        return result;
    }

    private static void requireInitializeResult(JsonNode node) {
        JsonNode result = requireResultObject(node);
        JsonNode protocolVersion = result.get("protocolVersion");
        if (protocolVersion == null
                || !protocolVersion.isTextual()
                || protocolVersion.textValue().isBlank()) {
            throw protocol("MCP initialize result must contain a protocolVersion");
        }
    }

    private static McpToolCallResponse parseToolCallResult(JsonNode node) {
        requireJsonRpc(node);
        JsonNode result = requireResultObject(node);

        boolean isError = false;
        JsonNode isErrorNode = result.get("isError");
        if (isErrorNode != null && !isErrorNode.isNull()) {
            if (!isErrorNode.isBoolean()) {
                throw protocol("MCP tools/call isError must be a boolean");
            }
            isError = isErrorNode.booleanValue();
        }

        JsonNode content = result.get("content");
        if (content != null && content.isNull()) {
            content = null;
        }
        if (content != null && !content.isArray()) {
            throw protocol("MCP tools/call content must be an array");
        }

        JsonNode structuredContent = result.get("structuredContent");
        if (structuredContent != null && structuredContent.isNull()) {
            structuredContent = null;
        }
        if (structuredContent != null && !structuredContent.isObject()) {
            throw protocol("MCP tools/call structuredContent must be an object");
        }

        if (content == null && structuredContent == null) {
            throw protocol(
                    "MCP tools/call result must contain content or structuredContent"
            );
        }
        return new McpToolCallResponse(isError, content, structuredContent);
    }

    private static McpRemoteTool parseTool(JsonNode toolNode) {
        if (toolNode == null || !toolNode.isObject()) {
            throw protocol("MCP tool entry must be an object");
        }
        JsonNode nameNode = toolNode.get("name");
        if (nameNode == null || !nameNode.isTextual() || nameNode.textValue().isBlank()) {
            throw protocol("MCP tool entry must contain a name");
        }
        JsonNode annotations = toolNode.get("annotations");
        boolean readOnly = false;
        boolean destructive = false;
        if (annotations != null && annotations.isObject()) {
            readOnly = booleanOrDefault(annotations.get("readOnlyHint"), false);
            destructive = booleanOrDefault(annotations.get("destructiveHint"), false);
        }
        return new McpRemoteTool(
                nameNode.textValue(),
                textOrNull(toolNode.get("title")),
                textOrNull(toolNode.get("description")),
                toolNode.get("inputSchema"),
                readOnly,
                destructive
        );
    }

    private static String textOrNull(JsonNode node) {
        return node != null && node.isTextual() ? node.textValue() : null;
    }

    private static boolean booleanOrDefault(JsonNode node, boolean defaultValue) {
        return node != null && node.isBoolean() ? node.booleanValue() : defaultValue;
    }

    private AuthHeader resolveAuthHeader(McpEndpointAuth auth, Mode mode) {
        if (auth == null || auth.authType() == null) {
            return null;
        }
        String type = auth.authType().trim().toUpperCase(Locale.ROOT);
        return switch (type) {
            case "NONE" -> null;
            case "BEARER_TOKEN" -> new AuthHeader(
                    "Authorization",
                    "Bearer " + secretResolver.resolveRequired(auth.secretRef())
            );
            case "API_KEY_HEADER" -> {
                String headerName = auth.authHeaderName();
                if (headerName == null || headerName.isBlank()) {
                    throw invalidAuth(mode);
                }
                yield new AuthHeader(headerName, secretResolver.resolveRequired(auth.secretRef()));
            }
            default -> throw invalidAuth(mode);
        };
    }

    private URI validateEndpoint(String endpointUrl) {
        URI validated = endpointValidator.validate(endpointUrl);
        if (validated == null) {
            throw new BusinessException(
                    ErrorCode.MCP_ENDPOINT_NOT_ALLOWED,
                    "MCP endpoint URL is not allowed"
            );
        }
        return validated;
    }

    private Duration remaining(Instant deadline, Mode mode, Runnable boundaryCheck) {
        Duration remaining = Duration.between(Instant.now(), deadline);
        if (remaining.isNegative() || remaining.isZero()) {
            if (mode == Mode.CALL) {
                runBoundary(boundaryCheck);
                throw new McpToolTimeoutException("MCP tool call timed out");
            }
            throw unreachable();
        }
        return remaining;
    }

    private static void runBoundary(Runnable boundaryCheck) {
        if (boundaryCheck != null) {
            boundaryCheck.run();
        }
    }

    private String buildInitializeBody() {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("jsonrpc", "2.0");
        root.put("id", "init-1");
        root.put("method", "initialize");
        ObjectNode params = root.putObject("params");
        params.put("protocolVersion", PROTOCOL_VERSION);
        params.putObject("capabilities");
        ObjectNode clientInfo = params.putObject("clientInfo");
        clientInfo.put("name", "agentflow-hub");
        clientInfo.put("version", "1.0.0");
        return writeJson(root);
    }

    private String buildInitializedBody() {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("jsonrpc", "2.0");
        root.put("method", "notifications/initialized");
        return writeJson(root);
    }

    private String buildToolsListBody(int page, String cursor) {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("jsonrpc", "2.0");
        root.put("id", "list-" + page);
        root.put("method", "tools/list");
        ObjectNode params = root.putObject("params");
        if (cursor != null) {
            params.put("cursor", cursor);
        }
        return writeJson(root);
    }

    private String buildToolCallBody(String remoteToolName, JsonNode arguments) {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("jsonrpc", "2.0");
        root.put("id", "call-1");
        root.put("method", "tools/call");
        ObjectNode params = root.putObject("params");
        params.put("name", remoteToolName);
        params.set("arguments", arguments == null ? objectMapper.createObjectNode() : arguments.deepCopy());
        return writeJson(root);
    }

    private String writeJson(JsonNode node) {
        try {
            return objectMapper.writeValueAsString(node);
        } catch (JsonProcessingException exception) {
            throw new BusinessException(
                    ErrorCode.SYS_INTERNAL_ERROR,
                    "MCP request could not be serialized"
            );
        }
    }

    private static void closeQuietly(InputStream stream) {
        if (stream == null) {
            return;
        }
        try {
            stream.close();
        } catch (IOException ignored) {
            // A failed close must not mask the classified failure.
        }
    }

    private static BusinessException unreachable() {
        return new BusinessException(
                ErrorCode.MCP_SERVER_UNREACHABLE,
                "MCP server is unreachable or timed out"
        );
    }

    private static BusinessException invalidAuth(Mode mode) {
        return new BusinessException(
                mode == Mode.CALL ? ErrorCode.MCP_TOOL_EXECUTION_FAILED : ErrorCode.MCP_SYNC_FAILED,
                "MCP auth configuration is invalid"
        );
    }

    private static BusinessException protocol(String message) {
        return new BusinessException(ErrorCode.MCP_PROTOCOL_ERROR, message);
    }

    private enum Mode {
        LIST,
        CALL
    }

    private record AuthHeader(String name, String value) {
    }

    private record Candidate(JsonNode node, boolean matchesId) {
    }
}
