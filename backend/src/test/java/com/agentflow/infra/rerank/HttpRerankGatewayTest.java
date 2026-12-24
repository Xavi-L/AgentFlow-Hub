package com.agentflow.infra.rerank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class HttpRerankGatewayTest {
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void unconfiguredGatewayReportsFalseAndFailsClosed() {
        RerankProperties props = new RerankProperties();
        HttpRerankGateway gateway = new HttpRerankGateway(props, objectMapper);
        assertThat(gateway.isConfigured()).isFalse();
        assertThat(gateway.modelName()).isNull();
        assertThatThrownBy(() -> gateway.rerank(new RerankRequest(
                "E_PAY_TIMEOUT", List.of(new RerankCandidate("1", "doc")), 1)))
                .isInstanceOfSatisfying(RerankGatewayException.class, ex ->
                        assertThat(ex.errorCode()).isEqualTo("RERANK_PROVIDER_FAILED"));
    }

    @Test
    void invokesHttpRerankEndpointAndParsesStandardAndDashScopeShapes() throws Exception {
        AtomicReference<String> authHeader = new AtomicReference<>();
        AtomicReference<String> requestBody = new AtomicReference<>();
        AtomicReference<String> responseBody = new AtomicReference<>("""
                {"model":"bge-reranker-v2-m3","results":[
                  {"index":1,"relevance_score":0.95},
                  {"index":0,"relevance_score":0.22}
                ]}
                """);
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/v1/rerank", exchange -> {
            authHeader.set(exchange.getRequestHeaders().getFirst("Authorization"));
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] bytes = responseBody.get().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        try {
            RerankProperties props = new RerankProperties();
            props.getRerank().setEnabled(true);
            props.getRerank().setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            props.getRerank().setApiKey("rerank-secret-token");
            props.getRerank().setModel("bge-reranker-v2-m3");
            props.getRerank().setTimeout(Duration.ofSeconds(3));
            HttpRerankGateway gateway = new HttpRerankGateway(props, objectMapper);

            assertThat(gateway.isConfigured()).isTrue();
            RerankResult result = gateway.rerank(new RerankRequest(
                    "E_PAY_TIMEOUT",
                    List.of(new RerankCandidate("10", "doc A"), new RerankCandidate("11", "doc B")),
                    2
            ));
            assertThat(authHeader.get()).isEqualTo("Bearer rerank-secret-token");
            JsonNode sent = objectMapper.readTree(requestBody.get());
            assertThat(sent.path("model").asText()).isEqualTo("bge-reranker-v2-m3");
            assertThat(sent.path("top_n").asInt()).isEqualTo(2);
            assertThat(sent.path("documents")).hasSize(2);
            assertThat(result.resolvedModel()).isEqualTo("bge-reranker-v2-m3");
            assertThat(result.items()).containsExactly(
                    new RerankScoredItem(1, 0.95),
                    new RerankScoredItem(0, 0.22)
            );

            // Also verify DashScope output.results shape.
            responseBody.set("""
                    {"output":{"results":[{"index":0,"relevance_score":0.88}]}}
                    """);
            RerankResult dashResult = gateway.rerank(new RerankRequest(
                    "E_PAY_TIMEOUT",
                    List.of(new RerankCandidate("10", "doc A")),
                    1
            ));
            assertThat(dashResult.items()).containsExactly(new RerankScoredItem(0, 0.88));

            // Out-of-range index fails closed without leaking endpoint or secret.
            responseBody.set("""
                    {"results":[{"index":99,"relevance_score":0.88}]}
                    """);
            assertThatThrownBy(() -> gateway.rerank(new RerankRequest(
                    "E_PAY_TIMEOUT", List.of(new RerankCandidate("10", "doc A")), 1)))
                    .isInstanceOfSatisfying(RerankGatewayException.class, ex -> {
                        assertThat(ex.errorCode()).isEqualTo("RERANK_PROVIDER_FAILED");
                        assertThat(ex.getMessage()).doesNotContain("rerank-secret-token", "127.0.0.1");
                    });
        } finally {
            server.stop(0);
        }
    }
}
