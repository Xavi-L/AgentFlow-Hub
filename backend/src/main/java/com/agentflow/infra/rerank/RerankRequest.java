package com.agentflow.infra.rerank;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

/** Bounded, provider-neutral request for cross-encoder reranking of Top-M candidates. */
public record RerankRequest(
        String query,
        List<RerankCandidate> candidates,
        int topN,
        Duration timeoutOverride
) {
    public RerankRequest(String query, List<RerankCandidate> candidates, int topN) {
        this(query, candidates, topN, null);
    }

    public RerankRequest {
        if (query == null || query.isBlank()) {
            throw new IllegalArgumentException("query must not be blank");
        }
        candidates = List.copyOf(Objects.requireNonNull(candidates, "candidates must not be null"));
        if (candidates.isEmpty()) {
            throw new IllegalArgumentException("candidates must not be empty");
        }
        if (topN < 1) {
            throw new IllegalArgumentException("topN must be positive");
        }
        if (timeoutOverride != null && (timeoutOverride.isZero() || timeoutOverride.isNegative())) {
            throw new IllegalArgumentException("timeoutOverride must be positive");
        }
    }
}
