package com.agentflow.infra.llm;

import java.util.Objects;

/** Text plus provider metadata returned by one completed synchronous or streaming chat call. */
public record LlmChatResult(
        String content,
        String resolvedModel,
        String finishReason,
        LlmTokenUsage usage,
        String providerRequestId,
        long latencyMs,
        Long firstTokenLatencyMs
) {
    /** Backward-compatible constructor for non-streaming chat calls. */
    public LlmChatResult(
            String content,
            String resolvedModel,
            String finishReason,
            LlmTokenUsage usage,
            String providerRequestId,
            long latencyMs
    ) {
        this(content, resolvedModel, finishReason, usage, providerRequestId, latencyMs, null);
    }

    public LlmChatResult {
        Objects.requireNonNull(content, "content must not be null");
        if (content.isBlank()) {
            throw new IllegalArgumentException("content must not be blank");
        }
        Objects.requireNonNull(usage, "usage must not be null");
        if (latencyMs < 0) {
            throw new IllegalArgumentException("latencyMs must not be negative");
        }
        if (firstTokenLatencyMs != null && firstTokenLatencyMs < 0) {
            throw new IllegalArgumentException("firstTokenLatencyMs must not be negative");
        }
    }
}
