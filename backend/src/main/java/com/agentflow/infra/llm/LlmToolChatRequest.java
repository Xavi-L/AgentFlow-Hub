package com.agentflow.infra.llm;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Provider-neutral input for one synchronous native tool-calling decision round.
 * Framework auto-execution is always disabled; V1.1 pins {@code parallelToolCalls = false}.
 */
public record LlmToolChatRequest(
        String modelProvider,
        String modelName,
        List<LlmMessage> messages,
        List<LlmToolDefinition> tools,
        boolean parallelToolCalls,
        BigDecimal temperature,
        BigDecimal topP,
        int maxOutputTokens,
        @JsonInclude(JsonInclude.Include.NON_NULL) String thinkingMode,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer timeoutSeconds
) {
    public LlmToolChatRequest {
        if (thinkingMode != null && !"disabled".equals(thinkingMode)) {
            throw new IllegalArgumentException("thinkingMode must be disabled when provided");
        }
        if (timeoutSeconds != null && (timeoutSeconds < 1 || timeoutSeconds > 600)) {
            throw new IllegalArgumentException("timeoutSeconds must be between 1 and 600 when provided");
        }
        messages = messages == null
                ? null
                : Collections.unmodifiableList(new ArrayList<>(messages));
        tools = tools == null
                ? List.of()
                : Collections.unmodifiableList(new ArrayList<>(tools));
    }
}
