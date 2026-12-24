package com.agentflow.infra.rerank;

import java.util.List;
import java.util.Objects;

/** Observed rerank output with resolved model name and stage latency. */
public record RerankResult(
        List<RerankScoredItem> items,
        String resolvedModel,
        long latencyMs
) {
    public RerankResult {
        items = List.copyOf(Objects.requireNonNull(items, "items must not be null"));
        if (latencyMs < 0) {
            throw new IllegalArgumentException("latencyMs must not be negative");
        }
    }
}
