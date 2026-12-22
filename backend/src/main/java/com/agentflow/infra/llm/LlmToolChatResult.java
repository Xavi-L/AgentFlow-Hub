package com.agentflow.infra.llm;

import java.util.List;
import java.util.Objects;

/** Native tool-calling output: either structured toolCalls or assistant text, plus provider metadata. */
public record LlmToolChatResult(
        String content,
        List<LlmToolCall> toolCalls,
        String resolvedModel,
        String finishReason,
        LlmTokenUsage usage,
        String providerRequestId,
        long latencyMs
) {
    public LlmToolChatResult {
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
        if (toolCalls.isEmpty() && (content == null || content.isBlank())) {
            throw new IllegalArgumentException("Either toolCalls or non-blank content must be present");
        }
        Objects.requireNonNull(usage, "usage must not be null");
        if (latencyMs < 0) {
            throw new IllegalArgumentException("latencyMs must not be negative");
        }
    }
}
