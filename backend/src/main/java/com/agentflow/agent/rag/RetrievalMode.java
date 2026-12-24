package com.agentflow.agent.rag;

import java.util.Set;

/** Frozen V1.3-A retrieval modes. Historical snapshots without this field default to VECTOR_ONLY. */
public enum RetrievalMode {
    VECTOR_ONLY,
    HYBRID_RRF,
    HYBRID_RRF_RERANK;

    public static final Set<String> NAMES = Set.of(
            VECTOR_ONLY.name(),
            HYBRID_RRF.name(),
            HYBRID_RRF_RERANK.name()
    );

    public static boolean isValid(String value) {
        return value != null && NAMES.contains(value);
    }

    public static RetrievalMode parseOrDefault(String value) {
        if (value == null || value.isBlank()) {
            return VECTOR_ONLY;
        }
        return RetrievalMode.valueOf(value);
    }
}
