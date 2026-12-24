package com.agentflow.agent.rag;

import com.agentflow.agent.trace.RagRetrievalHitRecord;
import java.util.List;
import java.util.Objects;

/** The exact bounded evidence supplied to this execution and retained in its retrieval Trace. */
public record SnapshotRagResult(
        String evidence,
        List<RagRetrievalHitRecord> hits,
        int candidateCount,
        int staleHitCount,
        String embeddingProfileCode,
        String retrievalMode,
        Integer vectorCandidateCount,
        Integer lexicalCandidateCount,
        Boolean rerankApplied,
        String rerankModel,
        Long vectorLatencyMs,
        Long lexicalLatencyMs,
        Long rerankLatencyMs
) {
    /** Backward-compatible V0.1–V1.2 constructor for VECTOR_ONLY results. */
    public SnapshotRagResult(
            String evidence,
            List<RagRetrievalHitRecord> hits,
            int candidateCount,
            int staleHitCount,
            String embeddingProfileCode
    ) {
        this(evidence, hits, candidateCount, staleHitCount, embeddingProfileCode,
                RetrievalMode.VECTOR_ONLY.name(), candidateCount, 0, false, null, null, null, null);
    }

    public SnapshotRagResult {
        Objects.requireNonNull(evidence, "evidence must not be null");
        hits = List.copyOf(hits);
        if (candidateCount < 0 || staleHitCount < 0 || staleHitCount > candidateCount) {
            throw new IllegalArgumentException("invalid retrieval candidate counts");
        }
        if (retrievalMode != null && !RetrievalMode.isValid(retrievalMode)) {
            throw new IllegalArgumentException("invalid retrievalMode");
        }
        if (vectorCandidateCount != null && vectorCandidateCount < 0) {
            throw new IllegalArgumentException("vectorCandidateCount must not be negative");
        }
        if (lexicalCandidateCount != null && lexicalCandidateCount < 0) {
            throw new IllegalArgumentException("lexicalCandidateCount must not be negative");
        }
        if (vectorLatencyMs != null && vectorLatencyMs < 0) {
            throw new IllegalArgumentException("vectorLatencyMs must not be negative");
        }
        if (lexicalLatencyMs != null && lexicalLatencyMs < 0) {
            throw new IllegalArgumentException("lexicalLatencyMs must not be negative");
        }
        if (rerankLatencyMs != null && rerankLatencyMs < 0) {
            throw new IllegalArgumentException("rerankLatencyMs must not be negative");
        }
    }
}
