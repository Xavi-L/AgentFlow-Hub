package com.agentflow.infra.llm;

import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

/** A transport that applies an explicit timeout without changing another call's client. */
public interface TimeoutAwareChatModel extends ChatModel {
    ChatResponse call(Prompt prompt, int timeoutSeconds);

    default Flux<ChatResponse> stream(Prompt prompt, int timeoutSeconds) {
        return stream(prompt);
    }
}
