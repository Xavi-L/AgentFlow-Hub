package com.agentflow.agent.rag;

/** Stable task-level RAG failure without leaking provider response or document content. */
public final class SnapshotRagException extends RuntimeException {
    private final String errorCode;

    public SnapshotRagException(String message) {
        this("RAG_RETRIEVAL_FAILED", message);
    }

    public SnapshotRagException(String errorCode, String message) {
        super(message);
        this.errorCode = errorCode == null || errorCode.isBlank() ? "RAG_RETRIEVAL_FAILED" : errorCode;
    }

    public String errorCode() {
        return errorCode;
    }
}
