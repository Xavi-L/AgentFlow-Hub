package com.agentflow.infra.rerank;

/** Raw rerank score for one input candidate index. */
public record RerankScoredItem(int index, double score) {
    public RerankScoredItem {
        if (index < 0) {
            throw new IllegalArgumentException("index must be non-negative");
        }
        if (!Double.isFinite(score)) {
            throw new IllegalArgumentException("score must be finite");
        }
    }
}
