package com.agentflow.infra.rerank;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.net.URI;
import java.net.URISyntaxException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestClient;

/**
 * OpenAI/Cohere/Jina/DashScope-compatible HTTP rerank adapter.
 * Enforces explicit connect/read timeouts, candidate ceiling, strict index bounds, and safe errors.
 */
public final class HttpRerankGateway implements RerankGateway {
    private static final int MAX_CANDIDATE_CONTENT_CHARS = 4000;

    private final boolean configured;
    private final String endpointUrl;
    private final String apiKey;
    private final String model;
    private final Duration defaultTimeout;
    private final int maxCandidates;
    private final ObjectMapper objectMapper;
    private final LongSupplier nanoTime;

    public HttpRerankGateway(RerankProperties properties, ObjectMapper objectMapper) {
        this(properties, objectMapper, System::nanoTime);
    }

    public HttpRerankGateway(RerankProperties properties, ObjectMapper objectMapper, LongSupplier nanoTime) {
        Objects.requireNonNull(properties, "properties must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime must not be null");
        RerankProperties.Rerank rerank = properties.getRerank();
        this.configured = rerank != null && rerank.isReady();
        if (this.configured) {
            this.endpointUrl = normalizeEndpoint(rerank.getBaseUrl(), rerank.getPath());
            this.apiKey = rerank.getApiKey() == null ? "" : rerank.getApiKey().trim();
            this.model = rerank.getModel().trim();
            this.defaultTimeout = requireTimeout(rerank.getTimeout());
            this.maxCandidates = Math.max(1, Math.min(50, rerank.getMaxCandidates()));
        } else {
            this.endpointUrl = null;
            this.apiKey = "";
            this.model = null;
            this.defaultTimeout = Duration.ofSeconds(10);
            this.maxCandidates = 20;
        }
    }

    @Override
    public boolean isConfigured() {
        return configured;
    }

    @Override
    public String modelName() {
        return model;
    }

    @Override
    public RerankResult rerank(RerankRequest request) {
        Objects.requireNonNull(request, "request must not be null");
        if (!configured) {
            throw new RerankGatewayException("Rerank provider is not configured");
        }
        if (request.candidates().size() > maxCandidates) {
            throw new RerankGatewayException("Rerank candidate count exceeds configured maximum");
        }
        Duration effectiveTimeout = defaultTimeout;
        if (request.timeoutOverride() != null && request.timeoutOverride().compareTo(effectiveTimeout) < 0) {
            effectiveTimeout = request.timeoutOverride();
        }
        int timeoutMs = Math.max(100, Math.toIntExact(Math.min(Integer.MAX_VALUE, effectiveTimeout.toMillis())));

        ObjectNode body = objectMapper.createObjectNode();
        body.put("model", model);
        body.put("query", request.query());
        body.put("top_n", Math.min(request.topN(), request.candidates().size()));
        ArrayNode documents = body.putArray("documents");
        for (RerankCandidate candidate : request.candidates()) {
            String content = candidate.content();
            if (content.length() > MAX_CANDIDATE_CONTENT_CHARS) {
                content = content.substring(0, MAX_CANDIDATE_CONTENT_CHARS);
            }
            documents.add(content);
        }

        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(timeoutMs);
        factory.setReadTimeout(timeoutMs);
        RestClient client = RestClient.builder().requestFactory(factory).build();

        long startedAt = nanoTime.getAsLong();
        String rawResponse;
        try {
            RestClient.RequestBodySpec spec = client.post()
                    .uri(endpointUrl)
                    .contentType(MediaType.APPLICATION_JSON)
                    .accept(MediaType.APPLICATION_JSON);
            if (!apiKey.isBlank()) {
                spec = spec.header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKey);
            }
            rawResponse = spec.body(body.toString())
                    .retrieve()
                    .body(String.class);
        } catch (RuntimeException failure) {
            throw new RerankGatewayException("Rerank provider request failed");
        }
        long latencyMs = TimeUnit.NANOSECONDS.toMillis(Math.max(0L, nanoTime.getAsLong() - startedAt));
        return parseResponse(rawResponse, request.candidates().size(), latencyMs);
    }

    private RerankResult parseResponse(String rawResponse, int candidateCount, long latencyMs) {
        if (rawResponse == null || rawResponse.isBlank()) {
            throw new RerankGatewayException("Rerank provider returned an empty response");
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(rawResponse);
        } catch (Exception ex) {
            throw new RerankGatewayException("Rerank provider returned malformed JSON");
        }
        if (root == null || !root.isObject()) {
            throw new RerankGatewayException("Rerank provider response must be a JSON object");
        }
        JsonNode resultsNode = root.get("results");
        if ((resultsNode == null || !resultsNode.isArray()) && root.path("output").path("results").isArray()) {
            resultsNode = root.path("output").path("results");
        }
        if (resultsNode == null || !resultsNode.isArray() || resultsNode.isEmpty()) {
            throw new RerankGatewayException("Rerank provider returned no scored results");
        }

        String resolvedModel = root.path("model").isTextual() && !root.path("model").textValue().isBlank()
                ? root.path("model").textValue().trim()
                : model;
        if (resolvedModel.length() > 128) {
            resolvedModel = resolvedModel.substring(0, 128);
        }

        List<RerankScoredItem> items = new ArrayList<>(resultsNode.size());
        Set<Integer> seenIndices = new HashSet<>();
        for (JsonNode entry : resultsNode) {
            if (!entry.isObject()) {
                throw new RerankGatewayException("Rerank provider result entry is invalid");
            }
            JsonNode indexNode = entry.get("index");
            JsonNode scoreNode = entry.has("relevance_score") ? entry.get("relevance_score") : entry.get("score");
            if (indexNode == null || !indexNode.isIntegralNumber() || !indexNode.canConvertToInt()
                    || scoreNode == null || !scoreNode.isNumber()) {
                throw new RerankGatewayException("Rerank provider result entry is missing index or score");
            }
            int idx = indexNode.intValue();
            double score = scoreNode.doubleValue();
            if (idx < 0 || idx >= candidateCount || !seenIndices.add(idx) || !Double.isFinite(score)) {
                throw new RerankGatewayException("Rerank provider returned an out-of-range or duplicate index");
            }
            items.add(new RerankScoredItem(idx, score));
        }
        return new RerankResult(items, resolvedModel, latencyMs);
    }

    private static String normalizeEndpoint(String baseUrl, String path) {
        String base = baseUrl.trim().replaceAll("/+$", "");
        String suffix = path == null || path.isBlank() ? "/rerank" : path.trim();
        if (!suffix.startsWith("/")) {
            suffix = "/" + suffix;
        }
        String combined = base.endsWith(suffix) ? base : base + suffix;
        try {
            URI uri = new URI(combined);
            boolean supported = "http".equalsIgnoreCase(uri.getScheme())
                    || "https".equalsIgnoreCase(uri.getScheme());
            if (!supported || uri.getHost() == null || uri.getUserInfo() != null
                    || uri.getQuery() != null || uri.getFragment() != null) {
                throw new IllegalArgumentException(
                        "agentflow.rag.rerank.base-url must be a valid HTTP(S) URL without credentials");
            }
        } catch (URISyntaxException ex) {
            throw new IllegalArgumentException(
                    "agentflow.rag.rerank.base-url must be a valid HTTP(S) URL without credentials");
        }
        return combined;
    }

    private static Duration requireTimeout(Duration timeout) {
        if (timeout == null || timeout.isZero() || timeout.isNegative()
                || timeout.compareTo(Duration.ofSeconds(120)) > 0) {
            throw new IllegalArgumentException("agentflow.rag.rerank.timeout must be between 1ms and 120s");
        }
        return timeout;
    }
}
