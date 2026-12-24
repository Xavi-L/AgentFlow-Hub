package com.agentflow.infra.llm;

import java.util.function.Consumer;

/** Provider-neutral boundary for LLM chat completions, tool decisions, and final-answer streaming. */
public interface LlmGateway {
    LlmChatResult chat(LlmChatRequest request);

    /**
     * Synchronous native tool-calling boundary with framework tool execution disabled.
     * Existing stubs that only serve STRICT_JSON chat inherit a safe fail-closed default.
     */
    default LlmToolChatResult chatWithTools(LlmToolChatRequest request) {
        throw new LlmGatewayException(
                LlmFailureType.CONFIGURATION,
                "Configured LLM gateway does not support native tool calling"
        );
    }

    /**
     * Streaming boundary reserved strictly for LLM_FINAL_GENERATION.
     * Calls onDelta sequentially with each non-empty text delta and returns the aggregated result.
     */
    default LlmChatResult streamChat(LlmChatRequest request, Consumer<String> onDelta) {
        throw new LlmGatewayException(
                LlmFailureType.CONFIGURATION,
                "Configured LLM gateway does not support streaming chat"
        );
    }
}
