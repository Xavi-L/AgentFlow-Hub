package com.agentflow.infra.llm;

import java.math.BigDecimal;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.EmptyUsage;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.openai.api.ResponseFormat;
import org.springframework.ai.retry.NonTransientAiException;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;

/** OpenAI-compatible Spring AI implementation of the V35 synchronous chat boundary. */
public final class SpringAiOpenAiCompatibleLlmGateway implements LlmGateway {
    public static final String SUPPORTED_PROVIDER = "openai-compatible";

    private static final BigDecimal MIN_TEMPERATURE = BigDecimal.ZERO;
    private static final BigDecimal MAX_TEMPERATURE = new BigDecimal("2");
    private static final BigDecimal MIN_TOP_P = BigDecimal.ZERO;
    private static final BigDecimal MAX_TOP_P = BigDecimal.ONE;
    private static final int MAX_STREAM_RESPONSE_BYTES = 192 * 1024;
    private static final long DEFAULT_STREAM_READ_TIMEOUT_SECONDS = 600L;
    private static final Object STREAM_COMPLETE = new Object();

    private record StreamError(Throwable error) { }

    private final ChatModel chatModel;
    private final LongSupplier nanoTime;

    public SpringAiOpenAiCompatibleLlmGateway(ChatModel chatModel) {
        this(chatModel, System::nanoTime);
    }

    SpringAiOpenAiCompatibleLlmGateway(ChatModel chatModel, LongSupplier nanoTime) {
        this.chatModel = Objects.requireNonNull(chatModel, "chatModel must not be null");
        this.nanoTime = Objects.requireNonNull(nanoTime, "nanoTime must not be null");
    }

    @Override
    public LlmChatResult chat(LlmChatRequest request) {
        validate(request);
        Prompt prompt = new Prompt(toSpringAiMessages(request.messages()), requestOptions(request));
        long startedAt = nanoTime.getAsLong();

        try {
            ChatResponse response = request.timeoutSeconds() != null && chatModel instanceof TimeoutAwareChatModel timedModel
                    ? timedModel.call(prompt, request.timeoutSeconds())
                    : chatModel.call(prompt);
            long latencyMs = elapsedMillis(startedAt, nanoTime.getAsLong());
            return toResult(response, latencyMs);
        } catch (LlmGatewayException failure) {
            throw failure;
        } catch (NonTransientAiException | TransientAiException providerFailure) {
            throw failure(LlmFailureType.PROVIDER_REJECTED, "LLM provider rejected the request");
        } catch (ResourceAccessException transportFailure) {
            if (hasTimeoutCause(transportFailure)) {
                throw failure(LlmFailureType.TIMEOUT, "LLM provider request timed out");
            }
            throw failure(LlmFailureType.TRANSPORT, "LLM provider could not be reached");
        } catch (RestClientException malformedResponse) {
            if (hasTimeoutCause(malformedResponse)) {
                throw failure(LlmFailureType.TIMEOUT, "LLM provider request timed out");
            }
            if (hasTransportCause(malformedResponse)) {
                throw failure(LlmFailureType.TRANSPORT, "LLM provider could not be reached");
            }
            throw failure(LlmFailureType.MALFORMED_RESPONSE, "LLM provider returned a malformed response");
        } catch (RuntimeException malformedResponse) {
            if (hasTimeoutCause(malformedResponse)) {
                throw failure(LlmFailureType.TIMEOUT, "LLM provider request timed out");
            }
            if (hasTransportCause(malformedResponse)) {
                throw failure(LlmFailureType.TRANSPORT, "LLM provider could not be reached");
            }
            throw failure(LlmFailureType.MALFORMED_RESPONSE, "LLM provider returned a malformed response");
        }
    }

    @Override
    public LlmToolChatResult chatWithTools(LlmToolChatRequest request) {
        validateToolRequest(request);
        Prompt prompt = new Prompt(toSpringAiMessages(request.messages()), toolRequestOptions(request));
        long startedAt = nanoTime.getAsLong();

        try {
            ChatResponse response = request.timeoutSeconds() != null && chatModel instanceof TimeoutAwareChatModel timedModel
                    ? timedModel.call(prompt, request.timeoutSeconds())
                    : chatModel.call(prompt);
            long latencyMs = elapsedMillis(startedAt, nanoTime.getAsLong());
            return toToolResult(response, latencyMs);
        } catch (LlmGatewayException failure) {
            throw failure;
        } catch (NonTransientAiException | TransientAiException providerFailure) {
            throw failure(LlmFailureType.PROVIDER_REJECTED, "LLM provider rejected the request");
        } catch (ResourceAccessException transportFailure) {
            if (hasTimeoutCause(transportFailure)) {
                throw failure(LlmFailureType.TIMEOUT, "LLM provider request timed out");
            }
            throw failure(LlmFailureType.TRANSPORT, "LLM provider could not be reached");
        } catch (RestClientException malformedResponse) {
            if (hasTimeoutCause(malformedResponse)) {
                throw failure(LlmFailureType.TIMEOUT, "LLM provider request timed out");
            }
            if (hasTransportCause(malformedResponse)) {
                throw failure(LlmFailureType.TRANSPORT, "LLM provider could not be reached");
            }
            throw failure(LlmFailureType.MALFORMED_RESPONSE, "LLM provider returned a malformed response");
        } catch (RuntimeException malformedResponse) {
            if (hasTimeoutCause(malformedResponse)) {
                throw failure(LlmFailureType.TIMEOUT, "LLM provider request timed out");
            }
            if (hasTransportCause(malformedResponse)) {
                throw failure(LlmFailureType.TRANSPORT, "LLM provider could not be reached");
            }
            throw failure(LlmFailureType.MALFORMED_RESPONSE, "LLM provider returned a malformed response");
        }
    }

    @Override
    public LlmChatResult streamChat(LlmChatRequest request, Consumer<String> onDelta) {
        validate(request);
        if (onDelta == null) {
            throw configurationFailure("onDelta consumer must not be null");
        }
        Prompt prompt = new Prompt(toSpringAiMessages(request.messages()), requestOptions(request, true));
        long startedAt = nanoTime.getAsLong();
        long timeoutNanos = TimeUnit.SECONDS.toNanos(
                request.timeoutSeconds() != null ? request.timeoutSeconds() : DEFAULT_STREAM_READ_TIMEOUT_SECONDS);
        long deadlineNanos = startedAt + timeoutNanos;

        Flux<ChatResponse> stream;
        try {
            stream = request.timeoutSeconds() != null && chatModel instanceof TimeoutAwareChatModel timedModel
                    ? timedModel.stream(prompt, request.timeoutSeconds())
                    : chatModel.stream(prompt);
        } catch (RuntimeException startFailure) {
            throw mapStreamFailure(startFailure, false, null, null, LlmTokenUsage.unknown(), null,
                    elapsedMillis(startedAt, nanoTime.getAsLong()));
        }
        if (stream == null) {
            throw failure(LlmFailureType.MALFORMED_RESPONSE, "LLM provider returned no response stream");
        }

        LinkedBlockingQueue<Object> queue = new LinkedBlockingQueue<>();
        Disposable subscription = stream.subscribe(
                chunk -> {
                    if (chunk != null) {
                        queue.offer(chunk);
                    }
                },
                error -> queue.offer(new StreamError(error)),
                () -> queue.offer(STREAM_COMPLETE)
        );

        StringBuilder fullText = new StringBuilder();
        int accumulatedBytes = 0;
        String resolvedModel = null;
        String providerRequestId = null;
        String finishReason = null;
        LlmTokenUsage usage = LlmTokenUsage.unknown();
        Long firstTokenLatencyMs = null;

        try {
            while (true) {
                long remainingNanos = deadlineNanos - nanoTime.getAsLong();
                if (remainingNanos <= 0) {
                    long latencyMs = elapsedMillis(startedAt, nanoTime.getAsLong());
                    LlmFailureMetadata meta = new LlmFailureMetadata(
                            resolvedModel, finishReason, usage, providerRequestId, latencyMs);
                    throw new LlmGatewayException(
                            firstTokenLatencyMs != null ? LlmFailureType.STREAM_INTERRUPTED : LlmFailureType.TIMEOUT,
                            firstTokenLatencyMs != null
                                    ? "LLM response stream timed out before completion"
                                    : "LLM provider request timed out",
                            meta
                    );
                }
                Object signal;
                try {
                    signal = queue.poll(Math.min(remainingNanos, TimeUnit.MILLISECONDS.toNanos(100)),
                            TimeUnit.NANOSECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    long latencyMs = elapsedMillis(startedAt, nanoTime.getAsLong());
                    LlmFailureMetadata meta = new LlmFailureMetadata(
                            resolvedModel, finishReason, usage, providerRequestId, latencyMs);
                    throw new LlmGatewayException(
                            LlmFailureType.STREAM_INTERRUPTED,
                            "LLM response stream was interrupted",
                            meta
                    );
                }
                if (signal == null) {
                    continue;
                }
                if (signal == STREAM_COMPLETE) {
                    break;
                }
                if (signal instanceof StreamError err) {
                    throw mapStreamFailure(err.error(), firstTokenLatencyMs != null, resolvedModel,
                            finishReason, usage, providerRequestId,
                            elapsedMillis(startedAt, nanoTime.getAsLong()));
                }
                ChatResponse chunk = (ChatResponse) signal;
                ChatResponseMetadata metadata = chunk.getMetadata();
                if (metadata != null) {
                    String model = nullIfBlank(metadata.getModel());
                    if (model != null) {
                        resolvedModel = model;
                    }
                    String reqId = nullIfBlank(metadata.getId());
                    if (reqId != null) {
                        providerRequestId = reqId;
                    }
                    LlmTokenUsage chunkUsage = tokenUsage(metadata);
                    if (chunkUsage.known()) {
                        usage = chunkUsage;
                    }
                }
                if (chunk.getResults() != null && !chunk.getResults().isEmpty()) {
                    if (chunk.getResults().size() > 1) {
                        long latencyMs = elapsedMillis(startedAt, nanoTime.getAsLong());
                        throw new LlmGatewayException(LlmFailureType.MALFORMED_RESPONSE,
                                "LLM provider stream must contain at most one choice",
                                new LlmFailureMetadata(resolvedModel, finishReason, usage, providerRequestId, latencyMs));
                    }
                    Generation generation = chunk.getResult();
                    if (generation != null && generation.getMetadata() != null) {
                        String chunkFinish = nullIfBlank(generation.getMetadata().getFinishReason());
                        if (chunkFinish != null) {
                            finishReason = chunkFinish.toLowerCase(Locale.ROOT);
                        }
                    }
                    String delta = generation == null || generation.getOutput() == null
                            ? null
                            : generation.getOutput().getText();
                    if (delta != null && !delta.isEmpty()) {
                        if (firstTokenLatencyMs == null) {
                            firstTokenLatencyMs = elapsedMillis(startedAt, nanoTime.getAsLong());
                        }
                        int deltaBytes = delta.getBytes(StandardCharsets.UTF_8).length;
                        if (accumulatedBytes + deltaBytes > MAX_STREAM_RESPONSE_BYTES) {
                            long latencyMs = elapsedMillis(startedAt, nanoTime.getAsLong());
                            throw new LlmGatewayException(LlmFailureType.OUTPUT_LIMIT,
                                    "LLM streamed response exceeded bounded output size",
                                    new LlmFailureMetadata(resolvedModel, finishReason, usage, providerRequestId, latencyMs));
                        }
                        accumulatedBytes += deltaBytes;
                        fullText.append(delta);
                        onDelta.accept(delta);
                    }
                }
            }
        } finally {
            subscription.dispose();
        }

        long latencyMs = elapsedMillis(startedAt, nanoTime.getAsLong());
        LlmFailureMetadata failureMetadata = new LlmFailureMetadata(
                resolvedModel, finishReason, usage, providerRequestId, latencyMs);
        if ("length".equals(finishReason)) {
            throw new LlmGatewayException(LlmFailureType.OUTPUT_LIMIT,
                    "LLM provider reached the output token limit before completing the response", failureMetadata);
        }
        String content = fullText.toString();
        if (content.isBlank()) {
            throw new LlmGatewayException(LlmFailureType.EMPTY_RESPONSE,
                    "LLM provider returned an empty response", failureMetadata);
        }
        if (finishReason == null) {
            throw new LlmGatewayException(LlmFailureType.STREAM_INTERRUPTED,
                    "LLM response stream ended without a finish reason", failureMetadata);
        }
        return new LlmChatResult(
                content,
                resolvedModel,
                finishReason,
                usage,
                providerRequestId,
                latencyMs,
                firstTokenLatencyMs
        );
    }

    private static LlmGatewayException mapStreamFailure(
            Throwable error,
            boolean receivedAnyDelta,
            String resolvedModel,
            String finishReason,
            LlmTokenUsage usage,
            String providerRequestId,
            long latencyMs
    ) {
        if (error instanceof LlmGatewayException existing) {
            return existing;
        }
        LlmFailureMetadata meta = new LlmFailureMetadata(
                resolvedModel, finishReason, usage, providerRequestId, latencyMs);
        if (receivedAnyDelta) {
            return new LlmGatewayException(
                    LlmFailureType.STREAM_INTERRUPTED,
                    "LLM response stream was interrupted before completion",
                    meta
            );
        }
        if (error instanceof WebClientResponseException
                || error instanceof NonTransientAiException
                || error instanceof TransientAiException) {
            return new LlmGatewayException(
                    LlmFailureType.PROVIDER_REJECTED,
                    "LLM provider rejected the request",
                    meta
            );
        }
        if (hasTimeoutCause(error)) {
            return new LlmGatewayException(
                    LlmFailureType.TIMEOUT,
                    "LLM provider request timed out",
                    meta
            );
        }
        if (hasTransportCause(error)) {
            return new LlmGatewayException(
                    LlmFailureType.TRANSPORT,
                    "LLM provider could not be reached",
                    meta
            );
        }
        return new LlmGatewayException(
                LlmFailureType.STREAM_INTERRUPTED,
                "LLM response stream was interrupted before completion",
                meta
        );
    }

    private static void validate(LlmChatRequest request) {
        if (request == null) {
            throw configurationFailure("LLM chat request must not be null");
        }
        validateCommon(request.modelProvider(), request.modelName(), request.messages(),
                request.temperature(), request.topP(), request.maxOutputTokens());
    }

    private static void validateToolRequest(LlmToolChatRequest request) {
        if (request == null) {
            throw configurationFailure("LLM tool chat request must not be null");
        }
        validateCommon(request.modelProvider(), request.modelName(), request.messages(),
                request.temperature(), request.topP(), request.maxOutputTokens());
        if (request.parallelToolCalls()) {
            throw configurationFailure("parallelToolCalls must be false");
        }
        Set<String> seenNames = new HashSet<>();
        for (LlmToolDefinition tool : request.tools()) {
            if (tool == null) {
                throw configurationFailure("tools must not contain null entries");
            }
            if (!seenNames.add(tool.name())) {
                throw configurationFailure("tools must not contain duplicate names");
            }
        }
    }

    private static void validateCommon(
            String modelProvider,
            String modelName,
            List<LlmMessage> messages,
            BigDecimal temperature,
            BigDecimal topP,
            int maxOutputTokens
    ) {
        if (!SUPPORTED_PROVIDER.equals(modelProvider)) {
            throw configurationFailure("modelProvider must be openai-compatible");
        }
        if (modelName == null || modelName.isBlank()) {
            throw configurationFailure("modelName must not be blank");
        }
        if (messages == null || messages.isEmpty()) {
            throw configurationFailure("messages must not be empty");
        }
        for (LlmMessage message : messages) {
            if (message == null) {
                throw configurationFailure("messages must not contain null entries");
            }
            if (message.role() == null) {
                throw configurationFailure("message role must not be null");
            }
            if (message.content() == null || message.content().isBlank()) {
                throw configurationFailure("message content must not be blank");
            }
        }
        if (temperature == null
                || temperature.compareTo(MIN_TEMPERATURE) < 0
                || temperature.compareTo(MAX_TEMPERATURE) > 0) {
            throw configurationFailure("temperature must be between 0 and 2");
        }
        if (topP == null
                || topP.compareTo(MIN_TOP_P) <= 0
                || topP.compareTo(MAX_TOP_P) > 0) {
            throw configurationFailure("topP must be greater than 0 and at most 1");
        }
        if (maxOutputTokens < 1) {
            throw configurationFailure("maxOutputTokens must be positive");
        }
    }

    private static OpenAiChatOptions toolRequestOptions(LlmToolChatRequest request) {
        var options = OpenAiChatOptions.builder()
                .model(request.modelName())
                .temperature(request.temperature().doubleValue())
                .topP(request.topP().doubleValue())
                .maxTokens(request.maxOutputTokens())
                .N(1)
                .internalToolExecutionEnabled(false);
        if (!request.tools().isEmpty()) {
            List<OpenAiApi.FunctionTool> functionTools = request.tools().stream()
                    .map(tool -> new OpenAiApi.FunctionTool(
                            OpenAiApi.FunctionTool.Type.FUNCTION,
                            new OpenAiApi.FunctionTool.Function(
                                    tool.description(),
                                    tool.name(),
                                    tool.inputSchema().toString()
                            )
                    ))
                    .toList();
            options.tools(functionTools);
            options.toolChoice("auto");
            options.parallelToolCalls(false);
        }
        if (request.thinkingMode() != null) {
            options.extraBody(Map.of("thinking", Map.of("type", request.thinkingMode())));
        }
        return options.build();
    }

    private static OpenAiChatOptions requestOptions(LlmChatRequest request) {
        return requestOptions(request, false);
    }

    private static OpenAiChatOptions requestOptions(LlmChatRequest request, boolean streaming) {
        var options = OpenAiChatOptions.builder()
                .model(request.modelName())
                .temperature(request.temperature().doubleValue())
                .topP(request.topP().doubleValue())
                .maxTokens(request.maxOutputTokens())
                .N(1)
                .internalToolExecutionEnabled(false);
        if (streaming) {
            options.streamUsage(true);
        }
        if (request.responseFormat() != null) {
            options.responseFormat(ResponseFormat.builder().type(ResponseFormat.Type.JSON_OBJECT).build());
        } else if (request.responseSchema() != null) {
            LlmResponseSchema schema = request.responseSchema();
            options.responseFormat(ResponseFormat.builder()
                    .type(ResponseFormat.Type.JSON_SCHEMA)
                    .jsonSchema(ResponseFormat.JsonSchema.builder()
                            .name(schema.name())
                            .schema(schema.schema().toString())
                            .strict(true)
                            .build())
                    .build());
        }
        if (request.thinkingMode() != null) {
            options.extraBody(Map.of("thinking", Map.of("type", request.thinkingMode())));
        }
        return options.build();
    }

    private static List<Message> toSpringAiMessages(List<LlmMessage> messages) {
        return messages.stream().map(SpringAiOpenAiCompatibleLlmGateway::toSpringAiMessage).toList();
    }

    private static Message toSpringAiMessage(LlmMessage message) {
        return switch (message.role()) {
            case SYSTEM -> new SystemMessage(message.content());
            case USER -> new UserMessage(message.content());
            case ASSISTANT -> new AssistantMessage(message.content());
        };
    }

    private static LlmChatResult toResult(ChatResponse response, long latencyMs) {
        if (response == null || response.getResults() == null || response.getResults().size() != 1) {
            throw failure(
                    LlmFailureType.MALFORMED_RESPONSE,
                    "LLM provider response must contain exactly one choice"
            );
        }

        Generation generation = response.getResult();
        String content = generation == null || generation.getOutput() == null
                ? null
                : generation.getOutput().getText();
        ChatResponseMetadata metadata = response.getMetadata();
        String resolvedModel = metadata == null ? null : nullIfBlank(metadata.getModel());
        String providerRequestId = metadata == null ? null : nullIfBlank(metadata.getId());
        String finishReason = generation == null || generation.getMetadata() == null
                ? null
                : nullIfBlank(generation.getMetadata().getFinishReason());
        if (finishReason != null) {
            finishReason = finishReason.toLowerCase(Locale.ROOT);
        }

        LlmTokenUsage usage = tokenUsage(metadata);
        LlmFailureMetadata failureMetadata = new LlmFailureMetadata(
                resolvedModel, finishReason, usage, providerRequestId, latencyMs);
        if ("length".equals(finishReason)) {
            throw new LlmGatewayException(LlmFailureType.OUTPUT_LIMIT,
                    "LLM provider reached the output token limit before completing the response", failureMetadata);
        }
        if (content == null || content.isBlank()) {
            throw new LlmGatewayException(LlmFailureType.EMPTY_RESPONSE,
                    "LLM provider returned an empty response", failureMetadata);
        }

        return new LlmChatResult(
                content,
                resolvedModel,
                finishReason,
                usage,
                providerRequestId,
                latencyMs
        );
    }

    private static LlmToolChatResult toToolResult(ChatResponse response, long latencyMs) {
        if (response == null || response.getResults() == null || response.getResults().size() != 1) {
            throw failure(
                    LlmFailureType.MALFORMED_RESPONSE,
                    "LLM provider response must contain exactly one choice"
            );
        }

        Generation generation = response.getResult();
        AssistantMessage output = generation == null ? null : generation.getOutput();
        String content = output == null ? null : output.getText();
        List<LlmToolCall> toolCalls = output == null || output.getToolCalls() == null
                ? List.of()
                : output.getToolCalls().stream()
                .map(tc -> new LlmToolCall(tc.id(), tc.name(), tc.arguments()))
                .toList();
        ChatResponseMetadata metadata = response.getMetadata();
        String resolvedModel = metadata == null ? null : nullIfBlank(metadata.getModel());
        String providerRequestId = metadata == null ? null : nullIfBlank(metadata.getId());
        String finishReason = generation == null || generation.getMetadata() == null
                ? null
                : nullIfBlank(generation.getMetadata().getFinishReason());
        if (finishReason != null) {
            finishReason = finishReason.toLowerCase(Locale.ROOT);
        }

        LlmTokenUsage usage = tokenUsage(metadata);
        LlmFailureMetadata failureMetadata = new LlmFailureMetadata(
                resolvedModel, finishReason, usage, providerRequestId, latencyMs);
        if ("length".equals(finishReason)) {
            throw new LlmGatewayException(LlmFailureType.OUTPUT_LIMIT,
                    "LLM provider reached the output token limit before completing the response", failureMetadata);
        }
        if (toolCalls.isEmpty() && (content == null || content.isBlank())) {
            throw new LlmGatewayException(LlmFailureType.EMPTY_RESPONSE,
                    "LLM provider returned an empty response", failureMetadata);
        }

        return new LlmToolChatResult(
                content,
                toolCalls,
                resolvedModel,
                finishReason,
                usage,
                providerRequestId,
                latencyMs
        );
    }

    private static LlmTokenUsage tokenUsage(ChatResponseMetadata metadata) {
        Usage usage = metadata == null ? null : metadata.getUsage();
        if (usage == null || usage instanceof EmptyUsage || usage.getNativeUsage() == null) {
            return LlmTokenUsage.unknown();
        }

        Integer inputTokens = usage.getPromptTokens();
        Integer outputTokens = usage.getCompletionTokens();
        Integer totalTokens = usage.getTotalTokens();
        if (inputTokens == null || outputTokens == null || totalTokens == null) {
            return LlmTokenUsage.unknown();
        }
        return LlmTokenUsage.known(inputTokens, outputTokens, totalTokens);
    }

    private static boolean hasTimeoutCause(Throwable failure) {
        Throwable current = failure;
        while (current != null) {
            if (current instanceof SocketTimeoutException
                    || current instanceof HttpTimeoutException
                    || current instanceof TimeoutException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static boolean hasTransportCause(Throwable failure) {
        Throwable current = failure;
        while (current != null) {
            if (current instanceof ConnectException
                    || current instanceof NoRouteToHostException
                    || current instanceof UnknownHostException
                    || current instanceof SocketException) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private static long elapsedMillis(long startedAt, long completedAt) {
        return TimeUnit.NANOSECONDS.toMillis(Math.max(0L, completedAt - startedAt));
    }

    private static String nullIfBlank(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static LlmGatewayException configurationFailure(String message) {
        return failure(LlmFailureType.CONFIGURATION, message);
    }

    private static LlmGatewayException failure(LlmFailureType type, String message) {
        return new LlmGatewayException(type, message);
    }
}
