package com.agentflow.infra.rerank;

import java.util.Objects;

/** One bounded candidate document sent to an external Rerank provider. */
public record RerankCandidate(String id, String content) {
    public RerankCandidate {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("candidate id must not be blank");
        }
        Objects.requireNonNull(content, "candidate content must not be null");
        if (content.isBlank()) {
            throw new IllegalArgumentException("candidate content must not be blank");
        }
    }
}
