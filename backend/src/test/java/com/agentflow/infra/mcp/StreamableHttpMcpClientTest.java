package com.agentflow.infra.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

class StreamableHttpMcpClientTest {

    private static final String ENDPOINT = "https://mcp.example.com/mcp";
    private static final InetAddress PUBLIC = ip("93.184.216.34");
    private static final InetAddress PRIVATE = ip("10.0.0.1");
    private static final String INIT_RESULT =
            "{\"jsonrpc\":\"2.0\",\"id\":\"init-1\",\"result\":{"
                    + "\"protocolVersion\":\"2025-03-26\",\"capabilities\":{},"
                    + "\"serverInfo\":{\"name\":\"demo\",\"version\":\"1.0.0\"}}}";

    @Test
    void shouldPerformJsonHandshakeForwardSessionIdAndApplyBearerAuth() {
        McpProperties properties = properties();
        properties.setSecrets(Map.of("token", "bearer-secret"));
        McpSecretResolver secretResolver = new McpSecretResolver(properties, key -> null);
        CallRecorder recorder = new CallRecorder();
        HttpClient httpClient = mockClient(recorder, sequence(
                request -> jsonResponse(INIT_RESULT, Map.of("mcp-session-id", "session-1")),
                request -> response(202, null, "", Map.of()),
                request -> jsonResponse(
                        listResult("list-1", null, tool("payment_status", true, false)),
                        Map.of()
                )
        ));
        StreamableHttpMcpClient client =
                client(properties, dnsReturning(PUBLIC), httpClient, secretResolver);

        List<McpRemoteTool> tools = client.listTools(
                ENDPOINT,
                new McpEndpointAuth("BEARER_TOKEN", null, "agentflow.mcp.secrets.token"),
                5000,
                32
        );

        assertThat(tools).hasSize(1);
        assertThat(tools.get(0).name()).isEqualTo("payment_status");
        assertThat(tools.get(0).readOnlyHint()).isTrue();
        assertThat(tools.get(0).destructiveHint()).isFalse();
        assertThat(tools.get(0).inputSchema()).isNotNull();
        assertThat(recorder.requests).hasSize(3);
        assertThat(recorder.bodies.get(0))
                .contains("\"method\":\"initialize\"")
                .contains("\"protocolVersion\":\"2025-03-26\"");
        assertThat(recorder.bodies.get(1)).contains("\"method\":\"notifications/initialized\"");
        assertThat(recorder.bodies.get(2))
                .contains("\"method\":\"tools/list\"")
                .contains("\"id\":\"list-1\"");
        for (HttpRequest request : recorder.requests) {
            assertThat(request.headers().firstValue("Authorization")).contains("Bearer bearer-secret");
            assertThat(request.headers().firstValue("MCP-Protocol-Version"))
                    .contains("2025-03-26");
            assertThat(request.headers().firstValue("Accept"))
                    .contains("application/json, text/event-stream");
        }
        assertThat(recorder.requests.get(1).headers().firstValue("Mcp-Session-Id"))
                .contains("session-1");
        assertThat(recorder.requests.get(2).headers().firstValue("Mcp-Session-Id"))
                .contains("session-1");
    }

    @Test
    void shouldApplyApiKeyHeaderAuth() {
        McpProperties properties = properties();
        properties.setSecrets(Map.of("apiKey", "key-secret"));
        McpSecretResolver secretResolver = new McpSecretResolver(properties, key -> null);
        CallRecorder recorder = new CallRecorder();
        HttpClient httpClient = mockClient(recorder, sequence(
                request -> jsonResponse(INIT_RESULT, Map.of()),
                request -> response(202, null, "", Map.of()),
                request -> jsonResponse(listResult("list-1", null, tool("order_query", true, false)), Map.of())
        ));
        StreamableHttpMcpClient client =
                client(properties, dnsReturning(PUBLIC), httpClient, secretResolver);

        List<McpRemoteTool> tools = client.listTools(
                ENDPOINT,
                new McpEndpointAuth("API_KEY_HEADER", "X-Api-Key", "agentflow.mcp.secrets.apiKey"),
                5000,
                32
        );

        assertThat(tools).hasSize(1);
        for (HttpRequest request : recorder.requests) {
            assertThat(request.headers().firstValue("X-Api-Key")).contains("key-secret");
            assertThat(request.headers().firstValue("Authorization")).isEmpty();
        }
    }

    @Test
    void shouldParseSseResponsesIncludingMultiLineData() {
        String initializeSse = ": keepalive\n\n"
                + "event: message\n"
                + "data: {\"jsonrpc\":\"2.0\",\"id\":\"init-1\",\n"
                + "data: \"result\":{\"protocolVersion\":\"2025-03-26\"}}\n\n";
        String toolsSse = "event: message\n"
                + "data: " + listResult("list-1", null, tool("merchant_risk_policy_query", true, false))
                + "\n\n";
        CallRecorder recorder = new CallRecorder();
        HttpClient httpClient = mockClient(recorder, sequence(
                request -> response(200, "text/event-stream", initializeSse, Map.of()),
                request -> response(202, null, "", Map.of()),
                request -> response(200, "text/event-stream", toolsSse, Map.of())
        ));
        StreamableHttpMcpClient client =
                client(properties(), dnsReturning(PUBLIC), httpClient, noneSecretResolver());

        List<McpRemoteTool> tools = client.listTools(ENDPOINT, McpEndpointAuth.none(), 5000, 32);

        assertThat(tools).hasSize(1);
        assertThat(tools.get(0).name()).isEqualTo("merchant_risk_policy_query");
        assertThat(tools.get(0).readOnlyHint()).isTrue();
    }

    @Test
    void shouldFollowNextCursorPagination() {
        CallRecorder recorder = new CallRecorder();
        HttpClient httpClient = mockClient(recorder, sequence(
                request -> jsonResponse(INIT_RESULT, Map.of()),
                request -> response(202, null, "", Map.of()),
                request -> jsonResponse(listResult("list-1", "c1", tool("first_tool", true, false)), Map.of()),
                request -> jsonResponse(listResult("list-2", null, tool("second_tool", true, false)), Map.of())
        ));
        StreamableHttpMcpClient client =
                client(properties(), dnsReturning(PUBLIC), httpClient, noneSecretResolver());

        List<McpRemoteTool> tools = client.listTools(ENDPOINT, McpEndpointAuth.none(), 5000, 32);

        assertThat(tools).extracting(McpRemoteTool::name)
                .containsExactly("first_tool", "second_tool");
        assertThat(recorder.requests).hasSize(4);
        assertThat(recorder.bodies.get(2)).doesNotContain("\"cursor\"");
        assertThat(recorder.bodies.get(3))
                .contains("\"id\":\"list-2\"")
                .contains("\"cursor\":\"c1\"");
    }

    @Test
    void shouldRejectDuplicateCursorLoop() {
        CallRecorder recorder = new CallRecorder();
        HttpClient httpClient = mockClient(recorder, sequence(
                request -> jsonResponse(INIT_RESULT, Map.of()),
                request -> response(202, null, "", Map.of()),
                request -> jsonResponse(listResult("list-1", "c1", tool("first_tool", true, false)), Map.of()),
                request -> jsonResponse(listResult("list-2", "c1", tool("second_tool", true, false)), Map.of())
        ));
        StreamableHttpMcpClient client =
                client(properties(), dnsReturning(PUBLIC), httpClient, noneSecretResolver());

        assertBusinessError(
                () -> client.listTools(ENDPOINT, McpEndpointAuth.none(), 5000, 32),
                ErrorCode.MCP_PROTOCOL_ERROR
        );
    }

    @Test
    void shouldRejectRedirects() {
        CallRecorder recorder = new CallRecorder();
        HttpClient httpClient = mockClient(recorder, sequence(
                request -> response(302, "text/plain", "", Map.of("location", "https://evil.example/mcp"))
        ));
        StreamableHttpMcpClient client =
                client(properties(), dnsReturning(PUBLIC), httpClient, noneSecretResolver());

        assertBusinessError(
                () -> client.listTools(ENDPOINT, McpEndpointAuth.none(), 5000, 32),
                ErrorCode.MCP_ENDPOINT_NOT_ALLOWED
        );
    }

    @Test
    void shouldRejectOversizedResponseBody() {
        McpProperties properties = properties();
        properties.setMaxResponseBytes(1024);
        CallRecorder recorder = new CallRecorder();
        HttpClient httpClient = mockClient(recorder, sequence(
                request -> jsonResponse("x".repeat(1025), Map.of())
        ));
        StreamableHttpMcpClient client =
                client(properties, dnsReturning(PUBLIC), httpClient, noneSecretResolver());

        assertBusinessError(
                () -> client.listTools(ENDPOINT, McpEndpointAuth.none(), 5000, 32),
                ErrorCode.MCP_RESULT_TOO_LARGE
        );
    }

    @Test
    void shouldRejectInvalidJson() {
        assertFirstResponseFails(
                "not-json",
                ErrorCode.MCP_PROTOCOL_ERROR
        );
    }

    @Test
    void shouldRejectResponseWithoutJsonRpcVersion() {
        assertFirstResponseFails(
                "{\"id\":\"init-1\",\"result\":{\"protocolVersion\":\"2025-03-26\"}}",
                ErrorCode.MCP_PROTOCOL_ERROR
        );
    }

    @Test
    void shouldRejectJsonRpcErrorWithoutLeakingUpstreamMessage() {
        CallRecorder recorder = new CallRecorder();
        HttpClient httpClient = mockClient(recorder, sequence(
                request -> jsonResponse(
                        "{\"jsonrpc\":\"2.0\",\"id\":\"init-1\","
                                + "\"error\":{\"code\":-32000,\"message\":\"secret upstream detail\"}}",
                        Map.of()
                )
        ));
        StreamableHttpMcpClient client =
                client(properties(), dnsReturning(PUBLIC), httpClient, noneSecretResolver());

        assertThatThrownBy(() -> client.listTools(ENDPOINT, McpEndpointAuth.none(), 5000, 32))
                .isInstanceOfSatisfying(BusinessException.class, exception -> {
                    assertThat(exception.getErrorCode()).isEqualTo(ErrorCode.MCP_PROTOCOL_ERROR);
                    assertThat(exception.getMessage()).doesNotContain("secret upstream detail");
                });
    }

    @Test
    void shouldMapIOExceptionToUnreachableWithoutLeakingSecrets() {
        McpProperties properties = properties();
        properties.setSecrets(Map.of("token", "super-secret"));
        McpSecretResolver secretResolver = new McpSecretResolver(properties, key -> null);
        CallRecorder recorder = new CallRecorder();
        HttpClient httpClient = mockClient(recorder, request -> {
            throw new IOException("super-secret " + ENDPOINT);
        });
        StreamableHttpMcpClient client =
                client(properties, dnsReturning(PUBLIC), httpClient, secretResolver);

        assertThatThrownBy(() -> client.listTools(
                ENDPOINT,
                new McpEndpointAuth("BEARER_TOKEN", null, "agentflow.mcp.secrets.token"),
                5000,
                32
        )).isInstanceOfSatisfying(BusinessException.class, exception -> {
            assertThat(exception.getErrorCode()).isEqualTo(ErrorCode.MCP_SERVER_UNREACHABLE);
            assertThat(exception.getMessage())
                    .doesNotContain("super-secret")
                    .doesNotContain("mcp.example.com");
        });
    }

    @Test
    void shouldMapHttpTimeoutToUnreachable() {
        CallRecorder recorder = new CallRecorder();
        HttpClient httpClient = mockClient(recorder, request -> {
            throw new HttpTimeoutException("timeout");
        });
        StreamableHttpMcpClient client =
                client(properties(), dnsReturning(PUBLIC), httpClient, noneSecretResolver());

        assertBusinessError(
                () -> client.listTools(ENDPOINT, McpEndpointAuth.none(), 5000, 32),
                ErrorCode.MCP_SERVER_UNREACHABLE
        );
    }

    @Test
    void shouldMapUnauthorizedToSyncFailedWithoutLeakingSecrets() {
        McpProperties properties = properties();
        properties.setSecrets(Map.of("token", "top-secret"));
        McpSecretResolver secretResolver = new McpSecretResolver(properties, key -> null);
        CallRecorder recorder = new CallRecorder();
        HttpClient httpClient = mockClient(recorder, sequence(
                request -> response(401, "text/plain", "top-secret", Map.of())
        ));
        StreamableHttpMcpClient client =
                client(properties, dnsReturning(PUBLIC), httpClient, secretResolver);

        assertThatThrownBy(() -> client.listTools(
                ENDPOINT,
                new McpEndpointAuth("BEARER_TOKEN", null, "agentflow.mcp.secrets.token"),
                5000,
                32
        )).isInstanceOfSatisfying(BusinessException.class, exception -> {
            assertThat(exception.getErrorCode()).isEqualTo(ErrorCode.MCP_SYNC_FAILED);
            assertThat(exception.getMessage()).isEqualTo("MCP server rejected authentication");
            assertThat(exception.getMessage()).doesNotContain("top-secret");
        });
    }

    @Test
    void shouldRejectDnsRebindingBetweenInitializeAndToolsList() {
        CallRecorder recorder = new CallRecorder();
        HttpClient httpClient = mockClient(recorder, sequence(
                request -> jsonResponse(INIT_RESULT, Map.of()),
                request -> response(202, null, "", Map.of()),
                request -> jsonResponse(listResult("list-1", null, tool("tool", true, false)), Map.of())
        ));
        DnsResolver dns = dnsSequence(
                new InetAddress[] {PUBLIC},
                new InetAddress[] {PUBLIC},
                new InetAddress[] {PRIVATE}
        );
        StreamableHttpMcpClient client =
                client(properties(), dns, httpClient, noneSecretResolver());

        assertBusinessError(
                () -> client.listTools(ENDPOINT, McpEndpointAuth.none(), 5000, 32),
                ErrorCode.MCP_ENDPOINT_NOT_ALLOWED
        );
        assertThat(recorder.requests).hasSize(2);
    }

    @Test
    void shouldCallToolWithJsonAndBearerAuth() {
        McpProperties properties = properties();
        properties.setSecrets(Map.of("token", "bearer-secret"));
        McpSecretResolver secretResolver = new McpSecretResolver(properties, key -> null);
        CallRecorder recorder = new CallRecorder();
        HttpClient httpClient = mockClient(recorder, sequence(
                request -> jsonResponse(INIT_RESULT, Map.of("mcp-session-id", "session-1")),
                request -> response(202, null, "", Map.of()),
                request -> jsonResponse(
                        toolCallResult(
                                "call-1",
                                "[{\"type\":\"text\",\"text\":\"ok\"}]",
                                "{\"status\":\"HEALTHY\"}",
                                false
                        ),
                        Map.of()
                )
        ));
        StreamableHttpMcpClient client =
                client(properties, dnsReturning(PUBLIC), httpClient, secretResolver);

        McpToolCallResponse response = client.callTool(
                ENDPOINT,
                new McpEndpointAuth("BEARER_TOKEN", null, "agentflow.mcp.secrets.token"),
                "payment_channel_status_query",
                null,
                5000,
                null
        );

        assertThat(response.isError()).isFalse();
        assertThat(response.structuredContent().get("status").asText()).isEqualTo("HEALTHY");
        assertThat(response.content()).hasSize(1);
        assertThat(recorder.requests).hasSize(3);
        assertThat(recorder.bodies.get(2))
                .contains("\"method\":\"tools/call\"")
                .contains("\"id\":\"call-1\"")
                .contains("\"name\":\"payment_channel_status_query\"")
                .contains("\"arguments\":{}");
        for (HttpRequest request : recorder.requests) {
            assertThat(request.headers().firstValue("Authorization"))
                    .contains("Bearer bearer-secret");
        }
        assertThat(recorder.requests.get(1).headers().firstValue("Mcp-Session-Id"))
                .contains("session-1");
        assertThat(recorder.requests.get(2).headers().firstValue("Mcp-Session-Id"))
                .contains("session-1");
    }

    @Test
    void shouldCallToolWithApiKeyHeaderAuth() {
        McpProperties properties = properties();
        properties.setSecrets(Map.of("apiKey", "key-secret"));
        McpSecretResolver secretResolver = new McpSecretResolver(properties, key -> null);
        CallRecorder recorder = new CallRecorder();
        HttpClient httpClient = mockClient(recorder, sequence(
                request -> jsonResponse(INIT_RESULT, Map.of()),
                request -> response(202, null, "", Map.of()),
                request -> jsonResponse(
                        toolCallResult("call-1", null, "{\"ok\":true}", false),
                        Map.of()
                )
        ));
        StreamableHttpMcpClient client =
                client(properties, dnsReturning(PUBLIC), httpClient, secretResolver);

        McpToolCallResponse response = client.callTool(
                ENDPOINT,
                new McpEndpointAuth("API_KEY_HEADER", "X-Api-Key", "agentflow.mcp.secrets.apiKey"),
                "order_query",
                new ObjectMapper().createObjectNode().put("orderNo", "o-1"),
                5000,
                null
        );

        assertThat(response.structuredContent().get("ok").asBoolean()).isTrue();
        assertThat(recorder.bodies.get(2)).contains("\"orderNo\":\"o-1\"");
        for (HttpRequest request : recorder.requests) {
            assertThat(request.headers().firstValue("X-Api-Key")).contains("key-secret");
            assertThat(request.headers().firstValue("Authorization")).isEmpty();
        }
    }

    @Test
    void shouldCallToolWithSseResponseMatchingCallId() {
        String sse = "event: message\n"
                + "data: " + toolCallResult("call-1", null, "{\"riskLevel\":\"HIGH\"}", false)
                + "\n\n";
        CallRecorder recorder = new CallRecorder();
        HttpClient httpClient = mockClient(recorder, sequence(
                request -> jsonResponse(INIT_RESULT, Map.of()),
                request -> response(202, null, "", Map.of()),
                request -> response(200, "text/event-stream", sse, Map.of())
        ));
        StreamableHttpMcpClient client =
                client(properties(), dnsReturning(PUBLIC), httpClient, noneSecretResolver());

        McpToolCallResponse response = client.callTool(
                ENDPOINT,
                McpEndpointAuth.none(),
                "merchant_risk_policy_query",
                null,
                5000,
                null
        );

        assertThat(response.structuredContent().get("riskLevel").asText()).isEqualTo("HIGH");
    }

    @Test
    void shouldParseToolCallIsError() {
        CallRecorder recorder = new CallRecorder();
        HttpClient httpClient = mockClient(recorder, sequence(
                request -> jsonResponse(INIT_RESULT, Map.of()),
                request -> response(202, null, "", Map.of()),
                request -> jsonResponse(
                        toolCallResult("call-1", null, "{\"error\":\"boom\"}", true),
                        Map.of()
                )
        ));
        StreamableHttpMcpClient client =
                client(properties(), dnsReturning(PUBLIC), httpClient, noneSecretResolver());

        McpToolCallResponse response = client.callTool(
                ENDPOINT,
                McpEndpointAuth.none(),
                "payment_channel_status_query",
                null,
                5000,
                null
        );

        assertThat(response.isError()).isTrue();
    }

    @Test
    void shouldRejectInvalidToolCallProtocol() {
        CallRecorder recorder = new CallRecorder();
        HttpClient httpClient = mockClient(recorder, sequence(
                request -> jsonResponse(INIT_RESULT, Map.of()),
                request -> response(202, null, "", Map.of()),
                request -> jsonResponse(
                        "{\"id\":\"call-1\",\"result\":{\"content\":[]}}",
                        Map.of()
                )
        ));
        StreamableHttpMcpClient client =
                client(properties(), dnsReturning(PUBLIC), httpClient, noneSecretResolver());

        assertBusinessError(
                () -> client.callTool(
                        ENDPOINT,
                        McpEndpointAuth.none(),
                        "payment_channel_status_query",
                        null,
                        5000,
                        null
                ),
                ErrorCode.MCP_PROTOCOL_ERROR
        );
    }

    @Test
    void shouldRejectToolCallRedirect() {
        CallRecorder recorder = new CallRecorder();
        HttpClient httpClient = mockClient(recorder, sequence(
                request -> jsonResponse(INIT_RESULT, Map.of()),
                request -> response(202, null, "", Map.of()),
                request -> response(302, "text/plain", "", Map.of("location", "https://evil.example"))
        ));
        StreamableHttpMcpClient client =
                client(properties(), dnsReturning(PUBLIC), httpClient, noneSecretResolver());

        assertBusinessError(
                () -> client.callTool(
                        ENDPOINT,
                        McpEndpointAuth.none(),
                        "payment_channel_status_query",
                        null,
                        5000,
                        null
                ),
                ErrorCode.MCP_ENDPOINT_NOT_ALLOWED
        );
    }

    @Test
    void shouldRejectOversizedToolCallResponse() {
        McpProperties properties = properties();
        properties.setMaxResponseBytes(512);
        CallRecorder recorder = new CallRecorder();
        HttpClient httpClient = mockClient(recorder, sequence(
                request -> jsonResponse(INIT_RESULT, Map.of()),
                request -> response(202, null, "", Map.of()),
                request -> jsonResponse(
                        toolCallResult("call-1", null, "{\"blob\":\"" + "x".repeat(1024) + "\"}", false),
                        Map.of()
                )
        ));
        StreamableHttpMcpClient client =
                client(properties, dnsReturning(PUBLIC), httpClient, noneSecretResolver());

        assertBusinessError(
                () -> client.callTool(
                        ENDPOINT,
                        McpEndpointAuth.none(),
                        "payment_channel_status_query",
                        null,
                        5000,
                        null
                ),
                ErrorCode.MCP_RESULT_TOO_LARGE
        );
    }

    @Test
    void shouldMapToolCallHttpTimeout() {
        CallRecorder recorder = new CallRecorder();
        HttpClient httpClient = mockClient(recorder, sequence(
                request -> jsonResponse(INIT_RESULT, Map.of()),
                request -> response(202, null, "", Map.of()),
                request -> {
                    throw new HttpTimeoutException("timeout");
                }
        ));
        StreamableHttpMcpClient client =
                client(properties(), dnsReturning(PUBLIC), httpClient, noneSecretResolver());

        assertThatThrownBy(() -> client.callTool(
                ENDPOINT,
                McpEndpointAuth.none(),
                "payment_channel_status_query",
                null,
                5000,
                null
        )).isInstanceOf(McpToolTimeoutException.class)
                .hasMessage("MCP tool call timed out");
    }

    @Test
    void shouldMapToolCallUnauthorized() {
        CallRecorder recorder = new CallRecorder();
        HttpClient httpClient = mockClient(recorder, sequence(
                request -> jsonResponse(INIT_RESULT, Map.of()),
                request -> response(202, null, "", Map.of()),
                request -> response(401, "text/plain", "denied", Map.of())
        ));
        StreamableHttpMcpClient client =
                client(properties(), dnsReturning(PUBLIC), httpClient, noneSecretResolver());

        assertThatThrownBy(() -> client.callTool(
                ENDPOINT,
                McpEndpointAuth.none(),
                "payment_channel_status_query",
                null,
                5000,
                null
        )).isInstanceOfSatisfying(BusinessException.class, exception -> {
            assertThat(exception.getErrorCode()).isEqualTo(ErrorCode.MCP_TOOL_EXECUTION_FAILED);
            assertThat(exception.getMessage()).isEqualTo("MCP server rejected authentication");
        });
    }

    @Test
    void shouldMapToolCallServerError() {
        CallRecorder recorder = new CallRecorder();
        HttpClient httpClient = mockClient(recorder, sequence(
                request -> jsonResponse(INIT_RESULT, Map.of()),
                request -> response(202, null, "", Map.of()),
                request -> response(500, "text/plain", "boom", Map.of())
        ));
        StreamableHttpMcpClient client =
                client(properties(), dnsReturning(PUBLIC), httpClient, noneSecretResolver());

        assertThatThrownBy(() -> client.callTool(
                ENDPOINT,
                McpEndpointAuth.none(),
                "payment_channel_status_query",
                null,
                5000,
                null
        )).isInstanceOfSatisfying(BusinessException.class, exception -> {
            assertThat(exception.getErrorCode()).isEqualTo(ErrorCode.MCP_TOOL_EXECUTION_FAILED);
            assertThat(exception.getMessage()).isEqualTo("MCP server returned HTTP 500");
        });
    }

    @Test
    void shouldRevalidateEndpointBeforeToolCall() {
        CallRecorder recorder = new CallRecorder();
        HttpClient httpClient = mockClient(recorder, sequence(
                request -> jsonResponse(INIT_RESULT, Map.of()),
                request -> response(202, null, "", Map.of()),
                request -> jsonResponse(
                        toolCallResult("call-1", null, "{\"ok\":true}", false),
                        Map.of()
                )
        ));
        DnsResolver dns = dnsSequence(
                new InetAddress[] {PUBLIC},
                new InetAddress[] {PUBLIC},
                new InetAddress[] {PRIVATE}
        );
        StreamableHttpMcpClient client =
                client(properties(), dns, httpClient, noneSecretResolver());

        assertBusinessError(
                () -> client.callTool(
                        ENDPOINT,
                        McpEndpointAuth.none(),
                        "payment_channel_status_query",
                        null,
                        5000,
                        null
                ),
                ErrorCode.MCP_ENDPOINT_NOT_ALLOWED
        );
        assertThat(recorder.requests).hasSize(2);
        assertThat(recorder.bodies).noneMatch(body -> body.contains("\"tools/call\""));
    }

    @Test
    void shouldAbortBeforeToolCallWhenBoundaryCheckFails() {
        CallRecorder recorder = new CallRecorder();
        HttpClient httpClient = mockClient(recorder, sequence(
                request -> jsonResponse(INIT_RESULT, Map.of()),
                request -> response(202, null, "", Map.of()),
                request -> jsonResponse(
                        toolCallResult("call-1", null, "{\"ok\":true}", false),
                        Map.of()
                )
        ));
        StreamableHttpMcpClient client =
                client(properties(), dnsReturning(PUBLIC), httpClient, noneSecretResolver());
        Runnable boundary = () -> {
            if (recorder.requests.size() >= 2) {
                throw new BoundaryAbortException();
            }
        };

        assertThatThrownBy(() -> client.callTool(
                ENDPOINT,
                McpEndpointAuth.none(),
                "payment_channel_status_query",
                null,
                5000,
                boundary
        )).isInstanceOf(BoundaryAbortException.class);
        assertThat(recorder.requests).hasSize(2);
        assertThat(recorder.bodies).noneMatch(body -> body.contains("\"tools/call\""));
    }

    @Test
    void shouldRejectBlankRemoteToolNameWithoutRequests() {
        CallRecorder recorder = new CallRecorder();
        HttpClient httpClient = mockClient(recorder, request -> jsonResponse(INIT_RESULT, Map.of()));
        StreamableHttpMcpClient client =
                client(properties(), dnsReturning(PUBLIC), httpClient, noneSecretResolver());

        assertThatThrownBy(() -> client.callTool(
                ENDPOINT,
                McpEndpointAuth.none(),
                "  ",
                null,
                5000,
                null
        )).isInstanceOfSatisfying(BusinessException.class, exception -> {
            assertThat(exception.getErrorCode()).isEqualTo(ErrorCode.MCP_TOOL_EXECUTION_FAILED);
            assertThat(exception.getMessage()).isEqualTo("MCP remote tool name is invalid");
        });
        assertThat(recorder.requests).isEmpty();
    }

    @Test
    void shouldMapNonPositiveTimeoutToTimeout() {
        CallRecorder recorder = new CallRecorder();
        HttpClient httpClient = mockClient(recorder, request -> jsonResponse(INIT_RESULT, Map.of()));
        StreamableHttpMcpClient client =
                client(properties(), dnsReturning(PUBLIC), httpClient, noneSecretResolver());

        assertThatThrownBy(() -> client.callTool(
                ENDPOINT,
                McpEndpointAuth.none(),
                "payment_channel_status_query",
                null,
                0,
                null
        )).isInstanceOf(McpToolTimeoutException.class);
        assertThat(recorder.requests).isEmpty();
    }

    @Test
    void shouldNotLeakEndpointOrSecretOnToolCallIOException() {
        McpProperties properties = properties();
        properties.setSecrets(Map.of("token", "super-secret"));
        McpSecretResolver secretResolver = new McpSecretResolver(properties, key -> null);
        CallRecorder recorder = new CallRecorder();
        HttpClient httpClient = mockClient(recorder, request -> {
            throw new IOException("super-secret " + ENDPOINT);
        });
        StreamableHttpMcpClient client =
                client(properties, dnsReturning(PUBLIC), httpClient, secretResolver);

        assertThatThrownBy(() -> client.callTool(
                ENDPOINT,
                new McpEndpointAuth("BEARER_TOKEN", null, "agentflow.mcp.secrets.token"),
                "payment_channel_status_query",
                null,
                5000,
                null
        )).isInstanceOfSatisfying(BusinessException.class, exception -> {
            assertThat(exception.getErrorCode()).isEqualTo(ErrorCode.MCP_SERVER_UNREACHABLE);
            assertThat(exception.getMessage())
                    .doesNotContain("super-secret")
                    .doesNotContain("mcp.example.com");
        });
    }

    @Test
    void shouldCallToolJsonHappyPathAndValidateEndpointPerRequest() throws Exception {
        McpProperties properties = properties();
        properties.setSecrets(Map.of("token", "bearer-secret"));
        McpSecretResolver secretResolver = new McpSecretResolver(properties, key -> null);
        CallRecorder recorder = new CallRecorder();
        HttpClient httpClient = mockClient(recorder, sequence(
                request -> jsonResponse(INIT_RESULT, Map.of("mcp-session-id", "session-1")),
                request -> response(202, null, "", Map.of()),
                request -> jsonResponse(
                        toolCallResult(
                                "call-1",
                                "[{\"type\":\"text\",\"text\":\"ok\"}]",
                                "{\"status\":\"HEALTHY\"}",
                                false
                        ),
                        Map.of()
                )
        ));
        McpEndpointValidator validator = mock(McpEndpointValidator.class);
        when(validator.validate(anyString())).thenAnswer(
                invocation -> URI.create(invocation.getArgument(0))
        );
        StreamableHttpMcpClient client =
                client(properties, validator, httpClient, secretResolver);

        McpToolCallResponse response = client.callTool(
                ENDPOINT,
                new McpEndpointAuth("BEARER_TOKEN", null, "agentflow.mcp.secrets.token"),
                "payment_channel_status_query",
                null,
                5000,
                null
        );

        assertThat(response.isError()).isFalse();
        assertThat(response.structuredContent().get("status").asText()).isEqualTo("HEALTHY");
        assertThat(recorder.requests).hasSize(3);
        assertThat(recorder.bodies.get(0)).contains("\"method\":\"initialize\"");
        assertThat(recorder.bodies.get(1)).contains("\"method\":\"notifications/initialized\"");
        assertThat(recorder.bodies.get(2))
                .contains("\"method\":\"tools/call\"")
                .contains("\"id\":\"call-1\"");
        verify(validator, times(3)).validate(ENDPOINT);
        for (HttpRequest request : recorder.requests) {
            assertThat(request.headers().firstValue("Authorization"))
                    .contains("Bearer bearer-secret");
        }
        assertThat(recorder.requests.get(1).headers().firstValue("Mcp-Session-Id"))
                .contains("session-1");
        assertThat(recorder.requests.get(2).headers().firstValue("Mcp-Session-Id"))
                .contains("session-1");
    }

    @Test
    void shouldCallToolJsonHappyPathWithApiKeyHeaderAndValidateEndpointPerRequest() throws Exception {
        McpProperties properties = properties();
        properties.setSecrets(Map.of("apiKey", "key-secret"));
        McpSecretResolver secretResolver = new McpSecretResolver(properties, key -> null);
        CallRecorder recorder = new CallRecorder();
        HttpClient httpClient = mockClient(recorder, sequence(
                request -> jsonResponse(INIT_RESULT, Map.of("mcp-session-id", "session-1")),
                request -> response(202, null, "", Map.of()),
                request -> jsonResponse(
                        toolCallResult("call-1", null, "{\"ok\":true}", false),
                        Map.of()
                )
        ));
        McpEndpointValidator validator = mock(McpEndpointValidator.class);
        when(validator.validate(anyString())).thenAnswer(
                invocation -> URI.create(invocation.getArgument(0))
        );
        StreamableHttpMcpClient client =
                client(properties, validator, httpClient, secretResolver);

        McpToolCallResponse response = client.callTool(
                ENDPOINT,
                new McpEndpointAuth("API_KEY_HEADER", "X-Api-Key", "agentflow.mcp.secrets.apiKey"),
                "order_query",
                null,
                5000,
                null
        );

        assertThat(response.structuredContent().get("ok").asBoolean()).isTrue();
        assertThat(recorder.requests).hasSize(3);
        verify(validator, times(3)).validate(ENDPOINT);
        for (HttpRequest request : recorder.requests) {
            assertThat(request.headers().firstValue("X-Api-Key")).contains("key-secret");
            assertThat(request.headers().firstValue("Authorization")).isEmpty();
        }
        assertThat(recorder.requests.get(1).headers().firstValue("Mcp-Session-Id"))
                .contains("session-1");
        assertThat(recorder.requests.get(2).headers().firstValue("Mcp-Session-Id"))
                .contains("session-1");
    }

    @Test
    void shouldRejectToolCallResultWithoutContentAndStructuredContent() {
        CallRecorder recorder = new CallRecorder();
        HttpClient httpClient = mockClient(recorder, sequence(
                request -> jsonResponse(INIT_RESULT, Map.of()),
                request -> response(202, null, "", Map.of()),
                request -> jsonResponse(
                        "{\"jsonrpc\":\"2.0\",\"id\":\"call-1\",\"result\":{\"isError\":false}}",
                        Map.of()
                )
        ));
        StreamableHttpMcpClient client =
                client(properties(), dnsReturning(PUBLIC), httpClient, noneSecretResolver());

        assertBusinessError(
                () -> client.callTool(
                        ENDPOINT,
                        McpEndpointAuth.none(),
                        "payment_channel_status_query",
                        null,
                        5000,
                        null
                ),
                ErrorCode.MCP_PROTOCOL_ERROR
        );
    }

    @Test
    void shouldRejectToolCallResultWithNonBooleanIsError() {
        CallRecorder recorder = new CallRecorder();
        HttpClient httpClient = mockClient(recorder, sequence(
                request -> jsonResponse(INIT_RESULT, Map.of()),
                request -> response(202, null, "", Map.of()),
                request -> jsonResponse(
                        "{\"jsonrpc\":\"2.0\",\"id\":\"call-1\",\"result\":{"
                                + "\"isError\":\"yes\",\"content\":[]}}",
                        Map.of()
                )
        ));
        StreamableHttpMcpClient client =
                client(properties(), dnsReturning(PUBLIC), httpClient, noneSecretResolver());

        assertBusinessError(
                () -> client.callTool(
                        ENDPOINT,
                        McpEndpointAuth.none(),
                        "payment_channel_status_query",
                        null,
                        5000,
                        null
                ),
                ErrorCode.MCP_PROTOCOL_ERROR
        );
    }

    @Test
    void shouldPreferBoundaryExceptionOverToolCallTimeout() {
        CallRecorder recorder = new CallRecorder();
        HttpClient httpClient = mockClient(recorder, sequence(
                request -> jsonResponse(INIT_RESULT, Map.of()),
                request -> response(202, null, "", Map.of()),
                request -> {
                    throw new HttpTimeoutException("timeout");
                }
        ));
        StreamableHttpMcpClient client =
                client(properties(), dnsReturning(PUBLIC), httpClient, noneSecretResolver());
        Runnable boundary = () -> {
            if (recorder.requests.size() >= 3) {
                throw new BoundaryAbortException();
            }
        };

        assertThatThrownBy(() -> client.callTool(
                ENDPOINT,
                McpEndpointAuth.none(),
                "payment_channel_status_query",
                null,
                5000,
                boundary
        )).isInstanceOf(BoundaryAbortException.class);
    }

    @Test
    void shouldNotLeakEndpointAuthOrSecretOnToolCallFailure() {
        McpProperties properties = properties();
        properties.setSecrets(Map.of("apiKey", "super-secret-key"));
        McpSecretResolver secretResolver = new McpSecretResolver(properties, key -> null);
        CallRecorder recorder = new CallRecorder();
        HttpClient httpClient = mockClient(recorder, sequence(
                request -> jsonResponse(INIT_RESULT, Map.of()),
                request -> response(202, null, "", Map.of()),
                request -> response(
                        500,
                        "text/plain",
                        "super-secret-key " + ENDPOINT,
                        Map.of()
                )
        ));
        StreamableHttpMcpClient client =
                client(properties, dnsReturning(PUBLIC), httpClient, secretResolver);

        assertThatThrownBy(() -> client.callTool(
                ENDPOINT,
                new McpEndpointAuth("API_KEY_HEADER", "X-Api-Key", "agentflow.mcp.secrets.apiKey"),
                "payment_channel_status_query",
                null,
                5000,
                null
        )).isInstanceOfSatisfying(BusinessException.class, exception -> {
            assertThat(exception.getErrorCode()).isEqualTo(ErrorCode.MCP_TOOL_EXECUTION_FAILED);
            assertThat(exception.getMessage())
                    .doesNotContain("super-secret-key")
                    .doesNotContain("mcp.example.com")
                    .doesNotContain("X-Api-Key");
        });
    }

    private static void assertFirstResponseFails(String body, ErrorCode expected) {
        CallRecorder recorder = new CallRecorder();
        HttpClient httpClient = mockClient(recorder, sequence(
                request -> jsonResponse(body, Map.of())
        ));
        StreamableHttpMcpClient client =
                client(properties(), dnsReturning(PUBLIC), httpClient, noneSecretResolver());

        assertBusinessError(
                () -> client.listTools(ENDPOINT, McpEndpointAuth.none(), 5000, 32),
                expected
        );
    }

    private static StreamableHttpMcpClient client(
            McpProperties properties,
            DnsResolver dnsResolver,
            HttpClient httpClient,
            McpSecretResolver secretResolver
    ) {
        return new StreamableHttpMcpClient(
                properties,
                new McpEndpointValidator(properties, dnsResolver),
                secretResolver,
                new ObjectMapper(),
                httpClient
        );
    }

    private static StreamableHttpMcpClient client(
            McpProperties properties,
            McpEndpointValidator endpointValidator,
            HttpClient httpClient,
            McpSecretResolver secretResolver
    ) {
        return new StreamableHttpMcpClient(
                properties,
                endpointValidator,
                secretResolver,
                new ObjectMapper(),
                httpClient
        );
    }

    private static McpSecretResolver noneSecretResolver() {
        return new McpSecretResolver(new McpProperties(), key -> null);
    }

    private static McpProperties properties() {
        McpProperties properties = new McpProperties();
        properties.setRequireHttps(true);
        properties.setAllowLoopbackForLocal(false);
        properties.setAllowedHosts(List.of("mcp.example.com"));
        return properties;
    }

    private static DnsResolver dnsReturning(InetAddress... addresses) {
        DnsResolver resolver = mock(DnsResolver.class);
        try {
            when(resolver.resolveAll(anyString())).thenReturn(addresses);
        } catch (UnknownHostException exception) {
            throw new IllegalStateException(exception);
        }
        return resolver;
    }

    private static DnsResolver dnsSequence(InetAddress[]... sequences) {
        DnsResolver resolver = mock(DnsResolver.class);
        try {
            when(resolver.resolveAll(anyString())).thenReturn(
                    sequences[0],
                    Arrays.copyOfRange(sequences, 1, sequences.length)
            );
        } catch (UnknownHostException exception) {
            throw new IllegalStateException(exception);
        }
        return resolver;
    }

    private static HttpClient mockClient(CallRecorder recorder, Responder responder) {
        HttpClient client = mock(HttpClient.class);
        try {
            doAnswer(invocation -> {
                HttpRequest request = invocation.getArgument(0);
                recorder.requests.add(request);
                recorder.bodies.add(readBody(request));
                return responder.respond(request);
            }).when(client).send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
        return client;
    }

    private static Responder sequence(Responder... responders) {
        AtomicInteger index = new AtomicInteger();
        return request -> {
            int current = index.getAndIncrement();
            if (current >= responders.length) {
                throw new IllegalStateException("Unexpected HTTP call: " + current);
            }
            return responders[current].respond(request);
        };
    }

    private static String readBody(HttpRequest request) {
        HttpRequest.BodyPublisher publisher = request.bodyPublisher().orElse(null);
        if (publisher == null) {
            return "";
        }
        CompletableFuture<byte[]> future = new CompletableFuture<>();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        publisher.subscribe(new Flow.Subscriber<ByteBuffer>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }

            @Override
            public void onNext(ByteBuffer item) {
                byte[] chunk = new byte[item.remaining()];
                item.get(chunk);
                out.writeBytes(chunk);
            }

            @Override
            public void onError(Throwable throwable) {
                future.completeExceptionally(throwable);
            }

            @Override
            public void onComplete() {
                future.complete(out.toByteArray());
            }
        });
        try {
            return new String(future.get(5, TimeUnit.SECONDS), StandardCharsets.UTF_8);
        } catch (Exception exception) {
            throw new IllegalStateException("Could not read request body", exception);
        }
    }

    private static HttpResponse<InputStream> jsonResponse(
            String body,
            Map<String, String> extraHeaders
    ) {
        return response(200, "application/json", body, extraHeaders);
    }

    @SuppressWarnings("unchecked")
    private static HttpResponse<InputStream> response(
            int status,
            String contentType,
            String body,
            Map<String, String> extraHeaders
    ) {
        Map<String, List<String>> headerMap = new LinkedHashMap<>();
        if (contentType != null) {
            headerMap.put("content-type", List.of(contentType));
        }
        extraHeaders.forEach((name, value) ->
                headerMap.put(name.toLowerCase(Locale.ROOT), List.of(value))
        );
        HttpHeaders headers = HttpHeaders.of(headerMap, (name, value) -> true);
        HttpResponse<InputStream> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        when(response.headers()).thenReturn(headers);
        when(response.body()).thenReturn(
                new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8))
        );
        return response;
    }

    private static String listResult(String id, String cursor, String... tools) {
        StringBuilder json = new StringBuilder()
                .append("{\"jsonrpc\":\"2.0\",\"id\":\"").append(id)
                .append("\",\"result\":{\"tools\":[")
                .append(String.join(",", tools))
                .append("]");
        if (cursor != null) {
            json.append(",\"nextCursor\":\"").append(cursor).append("\"");
        }
        json.append("}}");
        return json.toString();
    }

    private static String toolCallResult(
            String id,
            String contentJson,
            String structuredJson,
            boolean isError
    ) {
        StringBuilder json = new StringBuilder()
                .append("{\"jsonrpc\":\"2.0\",\"id\":\"").append(id)
                .append("\",\"result\":{\"isError\":").append(isError);
        if (contentJson != null) {
            json.append(",\"content\":").append(contentJson);
        }
        if (structuredJson != null) {
            json.append(",\"structuredContent\":").append(structuredJson);
        }
        json.append("}}");
        return json.toString();
    }

    private static String tool(String name, boolean readOnly, boolean destructive) {
        return "{\"name\":\"" + name + "\","
                + "\"title\":\"" + name + " title\","
                + "\"description\":\"" + name + " description\","
                + "\"inputSchema\":{\"type\":\"object\",\"properties\":{}},"
                + "\"annotations\":{\"readOnlyHint\":" + readOnly
                + ",\"destructiveHint\":" + destructive + "}}";
    }

    private static InetAddress ip(String literal) {
        try {
            return InetAddress.getByName(literal);
        } catch (UnknownHostException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static void assertBusinessError(ThrowingCallable callable, ErrorCode expected) {
        assertThatThrownBy(callable)
                .isInstanceOfSatisfying(BusinessException.class, exception ->
                        assertThat(exception.getErrorCode()).isEqualTo(expected)
                );
    }

    @FunctionalInterface
    private interface Responder {
        HttpResponse<InputStream> respond(HttpRequest request) throws Exception;
    }

    private static final class CallRecorder {
        private final List<HttpRequest> requests = new ArrayList<>();
        private final List<String> bodies = new ArrayList<>();
    }

    private static final class BoundaryAbortException extends RuntimeException {
    }
}
