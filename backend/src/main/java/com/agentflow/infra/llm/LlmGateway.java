package com.agentflow.infra.llm;

/** Synchronous, provider-neutral boundary for one non-streaming LLM chat completion. */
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
}
