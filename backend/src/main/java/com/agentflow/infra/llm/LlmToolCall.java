package com.agentflow.infra.llm;

/** One raw native tool call returned by a provider without executing it inside the framework. */
public record LlmToolCall(
        String id,
        String name,
        String rawArguments
) {
    public LlmToolCall {
        id = id == null || id.isBlank() ? null : id;
        name = name == null ? "" : name;
        rawArguments = rawArguments == null ? "" : rawArguments;
    }
}
