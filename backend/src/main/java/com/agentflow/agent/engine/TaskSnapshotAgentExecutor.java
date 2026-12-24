package com.agentflow.agent.engine;

import com.agentflow.agent.approval.model.ApprovalResumeCheckpoint;
import com.agentflow.agent.approval.model.ApprovalStatus;
import com.agentflow.agent.approval.model.ApprovalSuspension;
import com.agentflow.agent.approval.model.TaskResumeContext;
import com.agentflow.agent.configversion.ConfigCanonicalJson;
import com.agentflow.agent.rag.SnapshotRagResult;
import com.agentflow.agent.rag.SnapshotRagService;
import com.agentflow.agent.settings.AgentExecutionSettingsPolicy;
import com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot;
import com.agentflow.agent.settings.ResolvedAgentExecutionSettings;
import com.agentflow.agent.task.execution.TaskExecutionOutcome;
import com.agentflow.agent.task.execution.TaskExecutionRequest;
import com.agentflow.agent.task.execution.TaskTokenUsage;
import com.agentflow.agent.task.model.TaskEventType;
import com.agentflow.agent.task.model.TaskPhase;
import com.agentflow.agent.task.model.TaskTerminationReason;
import com.agentflow.agent.task.model.TokenUsageQuality;
import com.agentflow.agent.task.service.AgentTaskLifecycleTransactionService;
import com.agentflow.agent.trace.*;
import com.agentflow.agent.trace.model.RagRetrievalHitLogRecord;
import com.agentflow.agent.trace.model.RagRetrievalLogRecord;
import com.agentflow.agent.trace.repository.RagRetrievalHitLogMapper;
import com.agentflow.agent.trace.repository.RagRetrievalLogMapper;
import com.agentflow.infra.llm.*;
import com.agentflow.tool.ToolExecutionCommand;
import com.agentflow.tool.ToolExecutionResult;
import com.agentflow.tool.ToolRuntime;
import com.agentflow.tool.ToolSideEffectClass;
import com.agentflow.tool.policy.ToolApprovalRequiredException;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Autowired;

/** Real task execution loop. The Runner alone owns task terminal transitions and answer publication. */
@Component
public final class TaskSnapshotAgentExecutor {
    private static final Pattern CITATION = Pattern.compile("\\[(S\\d+)]");
    private static final Pattern CITATION_LIKE = Pattern.compile("\\[+[SC][^\\]]*(?:]+|$)");
    private final SnapshotRagService ragService;
    private final LlmGateway gateway;
    private final ToolRuntime tools;
    private final ExecutionRecorderFactory recorderFactory;
    private final AgentTaskLifecycleTransactionService lifecycle;
    private final AgentDecisionParser parser;
    private final NativeToolCallDecisionAdapter nativeDecisionAdapter;
    private final TaskPromptBuilder prompts;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final TaskExternalCallDeadline externalCalls;
    private final RagRetrievalLogMapper ragRetrievalLogMapper;
    private final RagRetrievalHitLogMapper ragRetrievalHitLogMapper;
    private final int decisionMaxOutputTokens;
    private final boolean decisionJsonSchemaEnabled;
    private final String decisionResponseFormat;
    private final String thinkingMode;
    private final Integer finalMaxOutputTokens;

    public TaskSnapshotAgentExecutor(SnapshotRagService ragService, LlmGateway gateway, ToolRuntime tools,
            ExecutionRecorderFactory recorderFactory, AgentTaskLifecycleTransactionService lifecycle,
            AgentDecisionParser parser, TaskPromptBuilder prompts, ObjectMapper mapper, Clock clock,
            TaskExecutionProperties executionProperties) {
        this(ragService, gateway, tools, recorderFactory, lifecycle, parser, prompts, mapper, clock,
                executionProperties, new TaskExternalCallDeadline(executionProperties),
                new NativeToolCallDecisionAdapter(mapper), null, null);
    }

    public TaskSnapshotAgentExecutor(SnapshotRagService ragService, LlmGateway gateway, ToolRuntime tools,
            ExecutionRecorderFactory recorderFactory, AgentTaskLifecycleTransactionService lifecycle,
            AgentDecisionParser parser, TaskPromptBuilder prompts, ObjectMapper mapper, Clock clock,
            TaskExecutionProperties executionProperties, TaskExternalCallDeadline externalCalls) {
        this(ragService, gateway, tools, recorderFactory, lifecycle, parser, prompts, mapper, clock,
                executionProperties, externalCalls, new NativeToolCallDecisionAdapter(mapper), null, null);
    }

    public TaskSnapshotAgentExecutor(SnapshotRagService ragService, LlmGateway gateway, ToolRuntime tools,
            ExecutionRecorderFactory recorderFactory, AgentTaskLifecycleTransactionService lifecycle,
            AgentDecisionParser parser, TaskPromptBuilder prompts, ObjectMapper mapper, Clock clock,
            TaskExecutionProperties executionProperties, TaskExternalCallDeadline externalCalls,
            NativeToolCallDecisionAdapter nativeDecisionAdapter) {
        this(ragService, gateway, tools, recorderFactory, lifecycle, parser, prompts, mapper, clock,
                executionProperties, externalCalls, nativeDecisionAdapter, null, null);
    }

    @Autowired
    public TaskSnapshotAgentExecutor(SnapshotRagService ragService, LlmGateway gateway, ToolRuntime tools,
            ExecutionRecorderFactory recorderFactory, AgentTaskLifecycleTransactionService lifecycle,
            AgentDecisionParser parser, TaskPromptBuilder prompts, ObjectMapper mapper, Clock clock,
            TaskExecutionProperties executionProperties, TaskExternalCallDeadline externalCalls,
            NativeToolCallDecisionAdapter nativeDecisionAdapter,
            RagRetrievalLogMapper ragRetrievalLogMapper,
            RagRetrievalHitLogMapper ragRetrievalHitLogMapper) {
        this.ragService = ragService;
        this.gateway = gateway;
        this.tools = tools;
        this.recorderFactory = recorderFactory;
        this.lifecycle = lifecycle;
        this.parser = parser;
        this.nativeDecisionAdapter = nativeDecisionAdapter;
        this.prompts = prompts;
        this.mapper = mapper;
        this.clock = clock;
        this.externalCalls = externalCalls;
        this.ragRetrievalLogMapper = ragRetrievalLogMapper;
        this.ragRetrievalHitLogMapper = ragRetrievalHitLogMapper;
        this.decisionMaxOutputTokens = executionProperties.getDecisionMaxOutputTokens();
        this.decisionJsonSchemaEnabled = executionProperties.isDecisionJsonSchemaEnabled();
        if (!executionProperties.isDecisionFormatExclusive()) {
            throw new IllegalArgumentException("decision JSON schema and JSON object modes are mutually exclusive");
        }
        this.decisionResponseFormat = executionProperties.isDecisionJsonObjectEnabled() ? "json_object" : null;
        this.thinkingMode = executionProperties.isProviderThinkingDisabled() ? "disabled" : null;
        this.finalMaxOutputTokens = executionProperties.getFinalMaxOutputTokens();
    }

    public TaskExecutionOutcome execute(TaskExecutionRequest request) {
        State state = new State(request);
        try {
            validate(request);
            boolean nativeToolCalling = state.settings != null
                    && AgentExecutionSettingsPolicy.NATIVE_TOOL_CALL.equals(
                            state.settings.effectiveDecisionProtocolMode());
            state.decisionResponseSchema = !nativeToolCalling
                    && (state.settings == null ? decisionJsonSchemaEnabled
                    : "JSON_SCHEMA".equals(state.settings.decisionResponseFormat()))
                    ? AgentDecisionResponseSchema.fromTools(mapper, request.executionSnapshot().tools()) : null;
            List<LlmToolDefinition> nativeTools = nativeToolCalling
                    ? nativeDecisionAdapter.projectTools(request.executionSnapshot().tools()) : List.of();
            state.recorder = recorderFactory.open(request.taskId());
            state.boundary();
            SnapshotRagResult rag;
            if (request.resumeContext() != null) {
                state.restoreFrom(request.resumeContext().checkpoint());
                rag = restorePersistedRag(request);
                handleResumedApproval(state, request.resumeContext());
            } else {
                rag = retrieve(state);
            }
            List<AgentToolSpec> allowedTools = request.executionSnapshot().tools().stream()
                    .map(tool -> new AgentToolSpec(Long.parseLong(tool.toolId()), tool.toolCode(),
                            tool.name(), tool.description(), tool.inputSchema())).toList();
            String plan = "Answer from the available evidence and state any limitations";
            TaskTerminationReason reason = TaskTerminationReason.ANSWERED;
            while (true) {
                state.boundary();
                if (state.turns >= request.executionSnapshot().agent().maxDecisionTurns()) {
                    reason = TaskTerminationReason.MAX_DECISION_TURNS;
                    break;
                }
                if (state.toolCalls >= request.executionSnapshot().agent().maxToolCalls()) {
                    reason = TaskTerminationReason.MAX_TOOL_CALLS;
                    break;
                }
                int remainingTurns = request.executionSnapshot().agent().maxDecisionTurns() - state.turns;
                int remainingTools = request.executionSnapshot().agent().maxToolCalls() - state.toolCalls;
                int finalInput = TaskTokenEstimator.inputTokens(
                        prompts.finalAnswer(request, rag, state.observations, plan));
                int desiredDecisionCap = state.settings == null
                        ? decisionMaxOutputTokens : state.settings.decisionMaxOutputTokens();
                AgentDecision decision;
                if (nativeToolCalling) {
                    List<LlmMessage> messages = prompts.nativeDecision(
                            request, rag, state.observations, remainingTurns, remainingTools);
                    int cap = outputCapForNativeTools(state, messages,
                            finalInput + request.finalTokenReserve(), desiredDecisionCap, nativeTools);
                    phase(state, TaskPhase.DECIDING);
                    decision = callNativeDecisionLlm(state, messages, nativeTools, cap, allowedTools);
                } else {
                    List<LlmMessage> messages = prompts.decision(
                            request, rag, state.observations, remainingTurns, remainingTools);
                    int cap = outputCap(state, messages, finalInput + request.finalTokenReserve(),
                            desiredDecisionCap, state.decisionResponseSchema);
                    phase(state, TaskPhase.DECIDING);
                    decision = callStrictDecisionWithOptionalRepair(
                            state, messages, cap, finalInput + request.finalTokenReserve(),
                            desiredDecisionCap, allowedTools);
                }
                if (decision instanceof FinalAnswerDecision finish) {
                    plan = finish.answerPlan();
                    break;
                }
                try {
                    invokeTool(state, (ToolCallDecision) decision);
                } catch (ForceFinalAnswerSignal forceFinal) {
                    plan = forceFinal.plan();
                    break;
                }
            }
            if (reason != TaskTerminationReason.ANSWERED) {
                state.observations.add(mapper.createObjectNode().put("type", "BUDGET_LIMIT")
                        .put("reason", reason.name()).put("readOnly", true));
                plan = "Give a limited answer from existing facts; execution stopped because " + reason.name();
            }
            List<LlmMessage> messages = prompts.finalAnswer(request, rag, state.observations, plan);
            // Optional extra output uses remaining budget; only the persisted reserve is guaranteed.
            int desiredFinalCap = state.settings != null ? state.settings.finalMaxOutputTokens()
                    : finalMaxOutputTokens == null ? request.finalTokenReserve()
                    : Math.max(request.finalTokenReserve(), finalMaxOutputTokens);
            int cap = outputCap(state, messages, 0, desiredFinalCap, null);
            // A final call must retain the entire frozen output reserve, not a silently reduced cap.
            if (cap < request.finalTokenReserve()) throw tokenExhausted();
            phase(state, TaskPhase.GENERATING);
            state.recorder.appendEvent(event(TaskEventType.FINAL_GENERATION_STARTED,
                    mapper.createObjectNode().put("maxOutputTokens", cap)));
            boolean streamFinal = state.settings != null && state.settings.effectiveFinalStreamingEnabled();
            if (streamFinal) {
                StreamedFinalResult streamed = callStreamingFinalLlm(state, messages, cap, rag);
                if (streamed.emittedChunkCount() > 0) {
                    return TaskExecutionOutcome.completedStreamed(streamed.answer(), reason, state.turns,
                            state.toolCalls, state.usage(), citations(streamed.answer(), rag));
                }
                return TaskExecutionOutcome.completed(streamed.answer(), reason, state.turns, state.toolCalls,
                        state.usage(), citations(streamed.answer(), rag));
            }
            String answer = callLlm(state, messages, cap, LlmCallType.FINAL_GENERATION, text -> {
                validateCitations(text, rag);
                return text;
            });
            return TaskExecutionOutcome.completed(answer, reason, state.turns, state.toolCalls,
                    state.usage(), citations(answer, rag));
        } catch (SuspendForApprovalSignal suspend) {
            // Keep the suspended TOOL_CALL step active until human approval/rejection/cancel/expiry resolves it.
            state.activeStep = null;
            return TaskExecutionOutcome.waitingApproval(
                    suspend.suspension(), state.turns, state.toolCalls, state.usage());
        } catch (TaskExecutionAbort abort) {
            return failure(state, abort);
        } catch (AgentExecutionException invalid) {
            return failure(state, new TaskExecutionAbort("AGENT_INVALID_DECISION", "Model decision is invalid"));
        } catch (RuntimeException ignored) {
            return failure(state, new TaskExecutionAbort("AGENT_EXECUTION_FAILED", "Task execution failed"));
        }
    }

    private SnapshotRagResult retrieve(State state) {
        phase(state, TaskPhase.RETRIEVING);
        StepHandle step = startStep(state, StepType.PRE_RETRIEVAL, "Snapshot-scoped knowledge retrieval");
        long started = System.nanoTime();
        SnapshotRagResult result;
        try {
            result = externalCalls.call(
                    () -> ragService.retrieve(state.request, () -> {
                        externalCalls.checkCurrentWorkBoundary();
                        state.boundary();
                    }), state.request.deadlineAt(), clock, state::boundary);
            state.boundary();
        } catch (RuntimeException ex) {
            TaskExecutionAbort abort = asAbort(ex, "RAG_RETRIEVAL_FAILED", "Knowledge retrieval failed");
            state.recorder.recordRagRetrieval(ragRecord(state, step, null, elapsed(started), abort));
            failStep(state, step, abort);
            throw abort;
        }
        state.recorder.recordRagRetrieval(ragRecord(state, step, result, elapsed(started), null));
        ObjectNode summary = mapper.createObjectNode().put("validHitCount", result.hits().size())
                .put("candidateCount", result.candidateCount()).put("staleHitCount", result.staleHitCount());
        if (result.retrievalMode() != null) {
            summary.put("retrievalMode", result.retrievalMode());
        }
        if (result.vectorCandidateCount() != null) {
            summary.put("vectorCandidateCount", result.vectorCandidateCount());
        }
        if (result.lexicalCandidateCount() != null) {
            summary.put("lexicalCandidateCount", result.lexicalCandidateCount());
        }
        if (result.rerankApplied() != null) {
            summary.put("rerankApplied", result.rerankApplied());
        }
        state.recorder.completeStep(step, new StepSummary(summary));
        state.activeStep = null;
        ObjectNode eventPayload = mapper.createObjectNode()
                .put("stepId", step.stepId())
                .put("validHitCount", result.hits().size())
                .put("candidateCount", result.candidateCount())
                .put("staleHitCount", result.staleHitCount());
        state.recorder.appendEvent(event(TaskEventType.RAG_FINISHED, eventPayload));
        return result;
    }

    private RagRetrievalRecord ragRecord(State state, StepHandle step, SnapshotRagResult result,
            long latency, TaskExecutionAbort error) {
        var retrieval = state.request.executionSnapshot().retrieval();
        String profile = result == null ? retrieval.knowledgeBases().stream()
                .map(AgentTaskExecutionSnapshot.KnowledgeBaseSnapshot::embeddingProfileCode)
                .findFirst().orElse("NONE") : result.embeddingProfileCode();
        return new RagRetrievalRecord(step, state.request.userInput(), profile,
                mapper.valueToTree(retrieval), retrieval.topK(), retrieval.similarityThreshold(),
                result == null ? 0 : result.candidateCount(), result == null ? 0 : result.hits().size(),
                result == null ? 0 : result.staleHitCount(), latency,
                error == null ? TraceRecordStatus.SUCCESS : TraceRecordStatus.FAILED,
                error == null ? null : error.code(), error == null ? null : error.getMessage(),
                result == null ? List.of() : result.hits(),
                result == null ? retrieval.effectiveRetrievalMode() : result.retrievalMode(),
                result == null ? null : result.vectorCandidateCount(),
                result == null ? null : result.lexicalCandidateCount(),
                result == null ? Boolean.FALSE : result.rerankApplied(),
                result == null ? null : result.rerankModel(),
                result == null ? null : result.vectorLatencyMs(),
                result == null ? null : result.lexicalLatencyMs(),
                result == null ? null : result.rerankLatencyMs());
    }

    private AgentDecision callStrictDecisionWithOptionalRepair(
            State state,
            List<LlmMessage> messages,
            int cap,
            int reservedForFinal,
            int desiredDecisionCap,
            List<AgentToolSpec> allowedTools
    ) {
        java.util.concurrent.atomic.AtomicReference<String> malformedOutput =
                new java.util.concurrent.atomic.AtomicReference<>();
        try {
            return callLlm(state, messages, cap, LlmCallType.DECISION, text -> {
                if (text.getBytes(StandardCharsets.UTF_8).length > 192 * 1024) {
                    throw new TaskExecutionAbort("AGENT_RESPONSE_LIMIT", "Model response exceeds the bounded output size");
                }
                try {
                    return parser.parse(text, allowedTools);
                } catch (AgentExecutionException invalid) {
                    malformedOutput.set(text);
                    throw invalid;
                }
            });
        } catch (TaskExecutionAbort primaryFailure) {
            String rawMalformed = malformedOutput.get();
            if (rawMalformed == null || !"AGENT_INVALID_DECISION".equals(primaryFailure.code())) {
                throw primaryFailure;
            }
            if (state.settings == null || !state.settings.effectiveDecisionRepairEnabled()) {
                throw primaryFailure;
            }
            if (state.request.cancellationProbe().isCancellationRequested()
                    || !clock.instant().isBefore(state.request.deadlineAt())) {
                state.boundary();
                throw primaryFailure;
            }
            List<LlmMessage> repairMessages;
            try {
                repairMessages = prompts.decisionRepair(state.request, rawMalformed);
            } catch (TaskExecutionAbort contextExceeded) {
                throw primaryFailure;
            }
            int repairCap = optionalOutputCap(
                    state, repairMessages, reservedForFinal, desiredDecisionCap, state.decisionResponseSchema);
            if (repairCap < 1) {
                // Insufficient remaining token budget after reserving final output: do not trigger repair.
                throw primaryFailure;
            }
            return callLlm(state, repairMessages, repairCap, LlmCallType.DECISION_REPAIR,
                    text -> parser.parse(text, allowedTools));
        }
    }

    private <T> T callLlm(State state, List<LlmMessage> messages, int cap,
            LlmCallType type, Function<String, T> validation) {
        state.boundary();
        boolean isDecisionLike = type == LlmCallType.DECISION || type == LlmCallType.DECISION_REPAIR;
        String stepTitle = switch (type) {
            case DECISION -> "Model decision";
            case DECISION_REPAIR -> "Repair malformed model decision";
            case FINAL_GENERATION -> "Final answer generation";
        };
        StepHandle step = startStep(state, type.requiredStepType(), stepTitle);
        var model = state.request.executionSnapshot().chatModel();
        LlmResponseSchema responseSchema = isDecisionLike ? state.decisionResponseSchema : null;
        String format = state.settings == null ? decisionResponseFormat
                : "JSON_OBJECT".equals(state.settings.decisionResponseFormat()) ? "json_object" : null;
        String thinking = state.settings == null ? thinkingMode
                : "DISABLED".equals(state.settings.thinkingMode()) ? "disabled" : null;
        Integer timeout = state.settings == null ? null : state.settings.modelCallTimeoutSeconds();
        LlmChatRequest request = new LlmChatRequest(model.provider(), model.model(), messages,
                model.temperature(), model.topP(), cap, responseSchema,
                isDecisionLike ? format : null, thinking, timeout);
        ObjectNode requestJson = (ObjectNode) mapper.valueToTree(request);
        if (isDecisionLike) {
            requestJson.put("decisionProtocolMode", AgentExecutionSettingsPolicy.STRICT_JSON);
        }
        long started = System.nanoTime();
        LlmChatResult result = null;
        TaskTokenUsage callUsage = null;
        java.util.concurrent.atomic.AtomicReference<LlmChatResult> observedResult = new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<TaskTokenUsage> observedUsage = new java.util.concurrent.atomic.AtomicReference<>();
        T validated;
        java.util.concurrent.atomic.AtomicBoolean callStarted = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            state.boundary();
            Instant callDeadline = state.request.deadlineAt();
            boolean callLimitFirst = timeout != null && clock.instant().plusSeconds(timeout).isBefore(callDeadline);
            if (callLimitFirst) callDeadline = clock.instant().plusSeconds(timeout);
            result = externalCalls.call(() -> {
                state.boundary();
                if (type == LlmCallType.DECISION) state.turns++;
                callStarted.set(true);
                return gateway.chat(request);
            }, callDeadline, clock, state::boundary, returned -> {
                observedResult.set(returned);
                if (returned != null) {
                    TaskTokenUsage usage = measuredUsage(returned, messages, responseSchema);
                    observedUsage.set(usage);
                    state.account(usage);
                }
            }, () -> new TaskExecutionAbort(callLimitFirst ? "AGENT_LLM_TIMEOUT" : "TASK_TIMED_OUT",
                    callLimitFirst ? "Model call exceeded its time limit" : "Task deadline was exceeded"),
                    () -> new TaskExecutionAbort("AGENT_EXECUTION_INTERRUPTED", "Task execution was interrupted"));
            if (result == null) throw new TaskExecutionAbort("AGENT_LLM_FAILED", "Model call returned no result");
            callUsage = observedUsage.get();
            state.boundary();
            if (state.usage().totalTokens() > state.request.executionSnapshot().agent().maxTotalTokens()) {
                throw tokenExhausted();
            }
            if ("length".equalsIgnoreCase(result.finishReason())) {
                throw new TaskExecutionAbort("AGENT_LLM_OUTPUT_LIMIT",
                        "Model reached its output limit before completing a response");
            }
            validated = validation.apply(result.content());
            if (result.content().getBytes(StandardCharsets.UTF_8).length > 192 * 1024) {
                throw new TaskExecutionAbort("AGENT_RESPONSE_LIMIT", "Model response exceeds the bounded output size");
            }
        } catch (RuntimeException ex) {
            result = observedResult.get();
            callUsage = observedUsage.get();
            LlmFailureMetadata failureMetadata = ex instanceof LlmGatewayException failure ? failure.metadata() : null;
            if (!callStarted.get()) {
                TaskExecutionAbort abort = asAbort(ex, "AGENT_LLM_FAILED", "Model call failed");
                failStep(state, step, abort);
                throw abort;
            }
            if (callUsage == null) {
                callUsage = failureMetadata == null ? null : knownUsage(failureMetadata.usage());
                // A provider failure may still have consumed tokens; estimate only when no usable usage returned.
                if (callUsage == null) callUsage = new TaskTokenUsage(
                        estimatedInputTokens(messages, responseSchema), cap, TokenUsageQuality.ESTIMATED);
                state.account(callUsage);
            }
            TaskExecutionAbort abort = asAbort(ex, "AGENT_LLM_FAILED", "Model call failed");
            // Failed decision/repair records deliberately have no raw response body: malformed JSON
            // cannot trigger the Trace JSON sanitizer and replace the original safe failure.
            state.recorder.recordLlmCall(llmRecord(step, type, request, requestJson, result,
                    callUsage, elapsed(started), null, abort, failureMetadata));
            failStep(state, step, abort);
            throw abort;
        }
        String traceResponse = isDecisionLike ? safeDecision((AgentDecision) validated) : result.content();
        state.recorder.recordLlmCall(llmRecord(step, type, request, requestJson, result,
                callUsage, elapsed(started), traceResponse, null));
        ObjectNode summary = mapper.createObjectNode().put("totalTokens", callUsage.totalTokens())
                .put("usageQuality", callUsage.quality().name());
        if (isDecisionLike) {
            summary.put("decisionType", validated instanceof ToolCallDecision ? "CALL_TOOL" : "FINISH");
            summary.put("decisionProtocolMode", AgentExecutionSettingsPolicy.STRICT_JSON);
            if (type == LlmCallType.DECISION_REPAIR) {
                summary.put("repaired", true);
                summary.put("repairAttempt", 1);
            }
        }
        state.recorder.completeStep(step, new StepSummary(summary));
        state.activeStep = null;
        if (isDecisionLike) {
            state.recorder.appendEvent(event(TaskEventType.DECISION_FINISHED, summary.put("stepId", step.stepId())));
        }
        return validated;
    }

    private StreamedFinalResult callStreamingFinalLlm(
            State state,
            List<LlmMessage> messages,
            int cap,
            SnapshotRagResult rag
    ) {
        state.boundary();
        StepHandle step = startStep(state, StepType.LLM_FINAL_GENERATION, "Final answer generation");
        var model = state.request.executionSnapshot().chatModel();
        String thinking = state.settings == null ? thinkingMode
                : "DISABLED".equals(state.settings.thinkingMode()) ? "disabled" : null;
        Integer timeout = state.settings == null ? null : state.settings.modelCallTimeoutSeconds();
        LlmChatRequest request = new LlmChatRequest(model.provider(), model.model(), messages,
                model.temperature(), model.topP(), cap, null, null, thinking, timeout);
        ObjectNode requestJson = (ObjectNode) mapper.valueToTree(request);
        long started = System.nanoTime();
        LlmChatResult result = null;
        TaskTokenUsage callUsage = null;
        java.util.concurrent.atomic.AtomicReference<LlmChatResult> observedResult =
                new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<TaskTokenUsage> observedUsage =
                new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicBoolean callStarted = new java.util.concurrent.atomic.AtomicBoolean();
        StreamChunkAggregator aggregator = new StreamChunkAggregator(
                mapper,
                (chunkIndex, text) -> {
                    if (!lifecycle.appendStreamedAnswerChunk(state.request.taskId(), chunkIndex, text)) {
                        state.boundary();
                        throw new TaskExecutionAbort("TASK_CANCELLED", "Task cancellation was requested");
                    }
                },
                () -> {
                    externalCalls.checkCurrentWorkBoundary();
                    state.boundary();
                }
        );
        try {
            state.boundary();
            Instant callDeadline = state.request.deadlineAt();
            boolean callLimitFirst = timeout != null && clock.instant().plusSeconds(timeout).isBefore(callDeadline);
            if (callLimitFirst) callDeadline = clock.instant().plusSeconds(timeout);
            result = externalCalls.call(() -> {
                state.boundary();
                callStarted.set(true);
                LlmChatResult streamed = gateway.streamChat(request, aggregator::accept);
                aggregator.finish();
                return streamed;
            }, callDeadline, clock, state::boundary, returned -> {
                observedResult.set(returned);
                if (returned != null) {
                    TaskTokenUsage usage = measuredUsage(returned, messages, null);
                    observedUsage.set(usage);
                    state.account(usage);
                }
            }, () -> new TaskExecutionAbort(callLimitFirst ? "AGENT_LLM_TIMEOUT" : "TASK_TIMED_OUT",
                    callLimitFirst ? "Model call exceeded its time limit" : "Task deadline was exceeded"),
                    () -> new TaskExecutionAbort("AGENT_EXECUTION_INTERRUPTED", "Task execution was interrupted"));
            if (result == null) {
                throw new TaskExecutionAbort("AGENT_LLM_FAILED", "Model call returned no result");
            }
            callUsage = observedUsage.get();
            state.boundary();
            if (state.usage().totalTokens() > state.request.executionSnapshot().agent().maxTotalTokens()) {
                throw tokenExhausted();
            }
            if ("length".equalsIgnoreCase(result.finishReason())) {
                throw new TaskExecutionAbort("AGENT_LLM_OUTPUT_LIMIT",
                        "Model reached its output limit before completing a response");
            }
            validateCitations(result.content(), rag);
            if (result.content().getBytes(StandardCharsets.UTF_8).length > 192 * 1024) {
                throw new TaskExecutionAbort("AGENT_RESPONSE_LIMIT", "Model response exceeds the bounded output size");
            }
        } catch (RuntimeException ex) {
            result = observedResult.get();
            callUsage = observedUsage.get();
            LlmFailureMetadata failureMetadata = ex instanceof LlmGatewayException failure ? failure.metadata() : null;
            if (!callStarted.get()) {
                TaskExecutionAbort abort = asAbort(ex, "AGENT_LLM_FAILED", "Model call failed");
                failStep(state, step, abort);
                throw abort;
            }
            if (callUsage == null) {
                callUsage = failureMetadata == null ? null : knownUsage(failureMetadata.usage());
                if (callUsage == null) {
                    int observedOut = TaskTokenEstimator.textTokens(aggregator.accumulatedText());
                    callUsage = new TaskTokenUsage(
                            estimatedInputTokens(messages, null),
                            Math.max(observedOut, cap),
                            TokenUsageQuality.ESTIMATED
                    );
                }
                state.account(callUsage);
            }
            TaskExecutionAbort abort = asAbort(ex, "AGENT_LLM_FAILED", "Model call failed");
            state.recorder.recordLlmCall(llmRecord(step, LlmCallType.FINAL_GENERATION, request, requestJson, result,
                    callUsage, elapsed(started), null, abort, failureMetadata,
                    result == null ? null : result.firstTokenLatencyMs(), Boolean.TRUE));
            failStep(state, step, abort);
            throw abort;
        }
        state.recorder.recordLlmCall(llmRecord(step, LlmCallType.FINAL_GENERATION, request, requestJson, result,
                callUsage, elapsed(started), result.content(), null, null,
                result.firstTokenLatencyMs(), Boolean.TRUE));
        ObjectNode summary = mapper.createObjectNode().put("totalTokens", callUsage.totalTokens())
                .put("usageQuality", callUsage.quality().name())
                .put("streamingApplied", true)
                .put("streamedChunkCount", aggregator.emittedChunkCount());
        if (result.firstTokenLatencyMs() != null) {
            summary.put("firstTokenLatencyMs", result.firstTokenLatencyMs());
        }
        state.recorder.completeStep(step, new StepSummary(summary));
        state.activeStep = null;
        return new StreamedFinalResult(result.content(), aggregator.emittedChunkCount());
    }

    private record StreamedFinalResult(String answer, int emittedChunkCount) { }

    private AgentDecision callNativeDecisionLlm(State state, List<LlmMessage> messages,
            List<LlmToolDefinition> nativeTools, int cap, List<AgentToolSpec> allowedTools) {
        state.boundary();
        StepHandle step = startStep(state, StepType.LLM_DECISION, "Model decision");
        var model = state.request.executionSnapshot().chatModel();
        String thinking = state.settings == null ? thinkingMode
                : "DISABLED".equals(state.settings.thinkingMode()) ? "disabled" : null;
        Integer timeout = state.settings == null ? null : state.settings.modelCallTimeoutSeconds();
        LlmToolChatRequest request = new LlmToolChatRequest(model.provider(), model.model(), messages,
                nativeTools, false, model.temperature(), model.topP(), cap, thinking, timeout);
        ObjectNode requestJson = (ObjectNode) mapper.valueToTree(request);
        requestJson.put("decisionProtocolMode", AgentExecutionSettingsPolicy.NATIVE_TOOL_CALL);
        long started = System.nanoTime();
        LlmToolChatResult result = null;
        TaskTokenUsage callUsage = null;
        java.util.concurrent.atomic.AtomicReference<LlmToolChatResult> observedResult =
                new java.util.concurrent.atomic.AtomicReference<>();
        java.util.concurrent.atomic.AtomicReference<TaskTokenUsage> observedUsage =
                new java.util.concurrent.atomic.AtomicReference<>();
        AgentDecision validated;
        java.util.concurrent.atomic.AtomicBoolean callStarted = new java.util.concurrent.atomic.AtomicBoolean();
        try {
            state.boundary();
            Instant callDeadline = state.request.deadlineAt();
            boolean callLimitFirst = timeout != null && clock.instant().plusSeconds(timeout).isBefore(callDeadline);
            if (callLimitFirst) callDeadline = clock.instant().plusSeconds(timeout);
            result = externalCalls.call(() -> {
                state.boundary();
                state.turns++;
                callStarted.set(true);
                return gateway.chatWithTools(request);
            }, callDeadline, clock, state::boundary, returned -> {
                observedResult.set(returned);
                if (returned != null) {
                    TaskTokenUsage usage = measuredToolUsage(returned, messages, nativeTools);
                    observedUsage.set(usage);
                    state.account(usage);
                }
            }, () -> new TaskExecutionAbort(callLimitFirst ? "AGENT_LLM_TIMEOUT" : "TASK_TIMED_OUT",
                    callLimitFirst ? "Model call exceeded its time limit" : "Task deadline was exceeded"),
                    () -> new TaskExecutionAbort("AGENT_EXECUTION_INTERRUPTED", "Task execution was interrupted"));
            if (result == null) throw new TaskExecutionAbort("AGENT_LLM_FAILED", "Model call returned no result");
            callUsage = observedUsage.get();
            state.boundary();
            if (state.usage().totalTokens() > state.request.executionSnapshot().agent().maxTotalTokens()) {
                throw tokenExhausted();
            }
            if ("length".equalsIgnoreCase(result.finishReason())) {
                throw new TaskExecutionAbort("AGENT_LLM_OUTPUT_LIMIT",
                        "Model reached its output limit before completing a response");
            }
            if (nativeResponseBytes(result) > 192 * 1024) {
                throw new TaskExecutionAbort("AGENT_RESPONSE_LIMIT", "Model response exceeds the bounded output size");
            }
            validated = nativeDecisionAdapter.toDecision(result, allowedTools);
        } catch (RuntimeException ex) {
            result = observedResult.get();
            callUsage = observedUsage.get();
            LlmFailureMetadata failureMetadata = ex instanceof LlmGatewayException failure ? failure.metadata() : null;
            if (!callStarted.get()) {
                TaskExecutionAbort abort = asAbort(ex, "AGENT_LLM_FAILED", "Model call failed");
                failStep(state, step, abort);
                throw abort;
            }
            if (callUsage == null) {
                callUsage = failureMetadata == null ? null : knownUsage(failureMetadata.usage());
                if (callUsage == null) callUsage = new TaskTokenUsage(
                        estimatedNativeInputTokens(messages, nativeTools), cap, TokenUsageQuality.ESTIMATED);
                state.account(callUsage);
            }
            TaskExecutionAbort abort = asAbort(ex, "AGENT_LLM_FAILED", "Model call failed");
            state.recorder.recordLlmCall(nativeLlmRecord(step, request, requestJson, result,
                    callUsage, elapsed(started), null, abort, failureMetadata));
            failStep(state, step, abort);
            throw abort;
        }
        String traceResponse = nativeDecisionAdapter.safeTraceResponse(validated, result);
        state.recorder.recordLlmCall(nativeLlmRecord(step, request, requestJson, result,
                callUsage, elapsed(started), traceResponse, null, null));
        ObjectNode summary = mapper.createObjectNode().put("totalTokens", callUsage.totalTokens())
                .put("usageQuality", callUsage.quality().name())
                .put("decisionType", validated instanceof ToolCallDecision ? "CALL_TOOL" : "FINISH")
                .put("decisionProtocolMode", AgentExecutionSettingsPolicy.NATIVE_TOOL_CALL);
        state.recorder.completeStep(step, new StepSummary(summary));
        state.activeStep = null;
        state.recorder.appendEvent(event(TaskEventType.DECISION_FINISHED, summary.put("stepId", step.stepId())));
        return validated;
    }

    private LlmCallRecord nativeLlmRecord(StepHandle step, LlmToolChatRequest request,
            JsonNode requestJson, LlmToolChatResult result, TaskTokenUsage usage,
            long latency, String response, TaskExecutionAbort error, LlmFailureMetadata metadata) {
        return new LlmCallRecord(step, LlmCallType.DECISION, request.modelProvider(), request.modelName(),
                optional(result != null ? result.resolvedModel() : metadata == null ? null : metadata.resolvedModel(), 128),
                requestJson, response,
                optional(result != null ? result.finishReason() : metadata == null ? null : metadata.finishReason(), 64),
                optional(result != null ? result.providerRequestId() : metadata == null ? null : metadata.providerRequestId(), 255),
                usage.inputTokens(), usage.outputTokens(), usage.totalTokens(), usage.quality(),
                result != null ? result.latencyMs() : metadata == null ? latency : metadata.latencyMs(),
                error == null ? TraceRecordStatus.SUCCESS : TraceRecordStatus.FAILED,
                error == null ? null : error.code(), error == null ? null : error.getMessage());
    }

    private LlmCallRecord llmRecord(StepHandle step, LlmCallType type, LlmChatRequest request,
            JsonNode requestJson, LlmChatResult result, TaskTokenUsage usage,
            long latency, String response, TaskExecutionAbort error) {
        return llmRecord(step, type, request, requestJson, result, usage, latency, response, error, null);
    }

    private LlmCallRecord llmRecord(StepHandle step, LlmCallType type, LlmChatRequest request,
            JsonNode requestJson, LlmChatResult result, TaskTokenUsage usage,
            long latency, String response, TaskExecutionAbort error, LlmFailureMetadata metadata) {
        return llmRecord(step, type, request, requestJson, result, usage, latency, response, error, metadata,
                result == null ? null : result.firstTokenLatencyMs(), null);
    }

    private LlmCallRecord llmRecord(StepHandle step, LlmCallType type, LlmChatRequest request,
            JsonNode requestJson, LlmChatResult result, TaskTokenUsage usage,
            long latency, String response, TaskExecutionAbort error, LlmFailureMetadata metadata,
            Long firstTokenLatencyMs, Boolean streamingApplied) {
        return new LlmCallRecord(step, type, request.modelProvider(), request.modelName(),
                optional(result != null ? result.resolvedModel() : metadata == null ? null : metadata.resolvedModel(), 128),
                requestJson, response,
                optional(result != null ? result.finishReason() : metadata == null ? null : metadata.finishReason(), 64),
                optional(result != null ? result.providerRequestId() : metadata == null ? null : metadata.providerRequestId(), 255),
                usage.inputTokens(), usage.outputTokens(), usage.totalTokens(), usage.quality(),
                result != null ? result.latencyMs() : metadata == null ? latency : metadata.latencyMs(),
                error == null ? TraceRecordStatus.SUCCESS : TraceRecordStatus.FAILED,
                error == null ? null : error.code(), error == null ? null : error.getMessage(),
                firstTokenLatencyMs, streamingApplied);
    }

    private SnapshotRagResult restorePersistedRag(TaskExecutionRequest request) {
        if (ragRetrievalLogMapper == null || ragRetrievalHitLogMapper == null) {
            return new SnapshotRagResult("", List.of(), 0, 0,
                    com.agentflow.agent.snapshot.AgentTaskSnapshotResolver.EMBEDDING_PROFILE_CODE);
        }
        List<RagRetrievalLogRecord> logs = ragRetrievalLogMapper.selectByTaskIdOrdered(request.taskId());
        if (logs.isEmpty()) {
            return new SnapshotRagResult("", List.of(), 0, 0,
                    com.agentflow.agent.snapshot.AgentTaskSnapshotResolver.EMBEDDING_PROFILE_CODE);
        }
        RagRetrievalLogRecord retrieval = logs.getFirst();
        List<RagRetrievalHitLogRecord> hitRows = ragRetrievalHitLogMapper.selectByTaskIdOrdered(request.taskId());
        List<RagRetrievalHitRecord> hits = new ArrayList<>(hitRows.size());
        for (RagRetrievalHitLogRecord row : hitRows) {
            if (!retrieval.getId().equals(row.getRetrievalId())) {
                continue;
            }
            JsonNode metadata;
            try {
                metadata = mapper.readTree(row.getMetadataSnapshotJson());
            } catch (JsonProcessingException ex) {
                metadata = mapper.createObjectNode();
            }
            hits.add(new RagRetrievalHitRecord(
                    row.getRankNo(),
                    row.getCitationId(),
                    row.getChunkIdSnapshot(),
                    row.getDocumentIdSnapshot(),
                    row.getKnowledgeBaseIdSnapshot(),
                    row.getVectorGeneration(),
                    row.getScore(),
                    row.getContentSnapshot(),
                    metadata
            ));
        }
        return new SnapshotRagResult(
                SnapshotRagService.formatEvidence(hits),
                hits,
                retrieval.getCandidateCount(),
                retrieval.getStaleHitCount(),
                retrieval.getEmbeddingProfileCode()
        );
    }

    private void handleResumedApproval(State state, TaskResumeContext resume) {
        StepHandle pendingStep = new StepHandle(
                state.request.taskId(),
                resume.stepId(),
                resume.checkpoint().pendingStepIndex(),
                StepType.TOOL_CALL
        );
        state.activeStep = pendingStep;
        ObjectNode eventData = mapper.createObjectNode()
                .put("stepId", pendingStep.stepId())
                .put("toolCode", resume.toolCode())
                .put("reused", false);

        if (resume.decision() == ApprovalStatus.REJECTED) {
            String reason = resume.decisionComment() == null || resume.decisionComment().isBlank()
                    ? "Human reviewer rejected tool execution"
                    : "Human reviewer rejected tool execution: " + resume.decisionComment();
            if (reason.length() > 500) {
                reason = reason.substring(0, 500);
            }
            state.toolCalls++;
            tools.recordApprovalRejected(ToolExecutionCommand.taskScoped(
                    resume.toolId(), state.request.taskId(), pendingStep.stepId(), state.request.userId(),
                    state.request.agentId(), state.request.executionSnapshot(), resume.argumentsSnapshot(),
                    state.request.deadlineAt(), state::boundary), reason);
            TaskExecutionAbort rejection = new TaskExecutionAbort("TOOL_APPROVAL_REJECTED", reason);
            failStep(state, pendingStep, rejection);
            state.recorder.appendEvent(event(TaskEventType.TOOL_FINISHED,
                    eventData.put("status", "REJECTED").put("errorCode", "TOOL_APPROVAL_REJECTED")));
            state.rejectedActionKeys.add(resume.checkpoint().duplicateKey());
            state.rejectedActionKeys.add(resume.toolCode());
            ObjectNode obs = mapper.createObjectNode()
                    .put("type", "TOOL_APPROVAL_REJECTED")
                    .put("toolCode", resume.toolCode())
                    .put("rejected", true)
                    .put("guidance", "Human reviewer rejected executing tool " + resume.toolCode()
                            + ". Do NOT request this write action again; synthesize a final answer based on existing read-only evidence.");
            if (resume.decisionComment() != null && !resume.decisionComment().isBlank()) {
                obs.put("decisionComment", resume.decisionComment());
            }
            state.observations.add(obs);
            return;
        }

        // APPROVED: execute the frozen write tool ONCE with deterministic idempotency key.
        phase(state, TaskPhase.EXECUTING_TOOL);
        try {
            state.boundary();
            state.toolCalls++;
            ToolExecutionCommand.ApprovalExecutionGrant grant = new ToolExecutionCommand.ApprovalExecutionGrant(
                    resume.approvalId(),
                    resume.inputSchemaHash(),
                    resume.argumentsHash(),
                    "task:" + state.request.taskId() + ":step:" + pendingStep.stepId()
            );
            ToolExecutionResult result = tools.execute(ToolExecutionCommand.taskScopedApproved(
                    resume.toolId(), state.request.taskId(), pendingStep.stepId(), state.request.userId(),
                    state.request.agentId(), state.request.executionSnapshot(), resume.argumentsSnapshot(),
                    state.request.deadlineAt(), state::boundary, grant));
            state.boundary();
            if (result == null || !result.success() || !resume.toolCode().equals(result.toolCode())
                    || result.summary() == null || result.summary().isBlank() || result.data() == null) {
                throw new TaskExecutionAbort("AGENT_TOOL_FAILED", "Approved tool execution failed");
            }
            ObjectNode observation = prompts.observation(resume.toolCode(), result.summary(), result.data(), false);
            state.observations.add(observation);
            state.boundary();
        } catch (RuntimeException ex) {
            TaskExecutionAbort abort = asAbort(ex, "AGENT_TOOL_FAILED", "Approved tool execution failed");
            failStep(state, pendingStep, abort);
            state.recorder.appendEvent(event(TaskEventType.TOOL_FINISHED,
                    eventData.put("status", "FAILED").put("errorCode", abort.code())));
            throw abort;
        }
        state.recorder.completeStep(pendingStep, new StepSummary(eventData));
        state.activeStep = null;
        state.recorder.appendEvent(event(TaskEventType.TOOL_FINISHED, eventData.put("status", "SUCCESS")));
    }

    private void invokeTool(State state, ToolCallDecision decision) {
        String key = duplicateKey(decision);
        if (state.rejectedActionKeys.contains(key) || state.rejectedActionKeys.contains(decision.toolCode())) {
            state.observations.add(mapper.createObjectNode()
                    .put("type", "TOOL_APPROVAL_REJECTED")
                    .put("toolCode", decision.toolCode())
                    .put("rejected", true)
                    .put("repeatBlocked", true)
                    .put("guidance", "Repeated request for human-rejected tool " + decision.toolCode()
                            + " was blocked. Proceed directly to final answer generation."));
            throw new ForceFinalAnswerSignal(
                    "Explain the diagnosis from existing read-only evidence and state clearly that "
                            + decision.toolCode() + " was not executed because human approval was rejected.");
        }
        var frozenTool = state.request.executionSnapshot().tools().stream()
                .filter(tool -> decision.toolId().toString().equals(tool.toolId()))
                .findFirst()
                .orElse(null);
        boolean cacheableReadOnly = frozenTool != null
                && ToolSideEffectClass.READ_ONLY.name().equals(frozenTool.effectiveSideEffectClass())
                && !frozenTool.effectiveRequiresConfirmation();
        int occurrences = state.duplicateCounts.merge(key, 1, Integer::sum);
        if (occurrences >= 3) {
            throw new TaskExecutionAbort("AGENT_DUPLICATE_TOOL_LOOP", "Repeated tool intent forms a loop");
        }
        boolean reuseCached = cacheableReadOnly && occurrences == 2 && state.cachedObservations.containsKey(key);
        phase(state, TaskPhase.EXECUTING_TOOL);
        StepHandle step = startStep(state, StepType.TOOL_CALL,
                reuseCached ? "Reuse existing tool observation" : "Execute snapshot tool");
        ObjectNode eventData = mapper.createObjectNode().put("stepId", step.stepId())
                .put("toolCode", decision.toolCode()).put("reused", reuseCached);
        state.recorder.appendEvent(event(TaskEventType.TOOL_STARTED, eventData));
        try {
            state.boundary();
            if (reuseCached) {
                tools.validateTaskSnapshot(ToolExecutionCommand.taskScoped(
                        decision.toolId(), state.request.taskId(), step.stepId(), state.request.userId(),
                        state.request.agentId(), state.request.executionSnapshot(), decision.arguments(),
                        state.request.deadlineAt(), state::boundary));
                ObjectNode reused = state.cachedObservations.get(key).deepCopy();
                reused.put("reused", true);
                state.observations.add(reused);
            } else {
                ToolExecutionResult result = tools.execute(ToolExecutionCommand.taskScopedSuspendable(
                        decision.toolId(), state.request.taskId(), step.stepId(), state.request.userId(),
                        state.request.agentId(), state.request.executionSnapshot(), decision.arguments(),
                        state.request.deadlineAt(), state::boundary));
                state.toolCalls++;
                state.boundary();
                if (result == null || !result.success() || !decision.toolCode().equals(result.toolCode())
                        || result.summary() == null || result.summary().isBlank() || result.data() == null) {
                    throw new TaskExecutionAbort("AGENT_TOOL_FAILED", "Tool execution failed");
                }
                ObjectNode observation = prompts.observation(decision.toolCode(), result.summary(), result.data(), false);
                state.observations.add(observation);
                if (cacheableReadOnly) {
                    state.cachedObservations.put(key, observation);
                }
            }
            state.boundary();
        } catch (ToolApprovalRequiredException required) {
            state.boundary();
            long remainingMs = Math.max(1000L, Duration.between(clock.instant(), state.request.deadlineAt()).toMillis());
            Map<String, Integer> checkpointDuplicates = new HashMap<>(state.duplicateCounts);
            checkpointDuplicates.compute(key, (ignored, count) -> count == null || count <= 1 ? null : count - 1);
            ApprovalResumeCheckpoint checkpoint = new ApprovalResumeCheckpoint(
                    ApprovalResumeCheckpoint.SCHEMA_VERSION,
                    remainingMs,
                    state.turns,
                    state.toolCalls,
                    state.inputTokens,
                    state.outputTokens,
                    state.exact,
                    state.estimated,
                    step.stepId(),
                    step.stepIndex(),
                    decision.toolId(),
                    decision.toolCode(),
                    key,
                    state.observations.stream().map(node -> (JsonNode) node.deepCopy()).toList(),
                    checkpointDuplicates,
                    copyObjectMap(state.cachedObservations),
                    new HashSet<>(state.rejectedActionKeys)
            );
            String argsHash = ConfigCanonicalJson.sha256(required.arguments());
            ApprovalSuspension suspension = new ApprovalSuspension(
                    step.stepId(),
                    decision.toolId(),
                    required.tool().toolCode(),
                    required.tool().name(),
                    required.tool().effectiveSideEffectClass(),
                    required.frozenTool().inputSchemaHash(),
                    required.arguments(),
                    argsHash,
                    required.evaluation(),
                    checkpoint
            );
            throw new SuspendForApprovalSignal(suspension);
        } catch (RuntimeException ex) {
            if (!reuseCached) {
                state.toolCalls++;
            }
            TaskExecutionAbort abort = asAbort(ex, "AGENT_TOOL_FAILED", "Tool execution failed");
            failStep(state, step, abort);
            state.recorder.appendEvent(event(TaskEventType.TOOL_FINISHED,
                    eventData.put("status", "FAILED").put("errorCode", abort.code())));
            throw abort;
        }
        state.recorder.completeStep(step, new StepSummary(eventData));
        state.activeStep = null;
        state.recorder.appendEvent(event(TaskEventType.TOOL_FINISHED, eventData.put("status", "SUCCESS")));
    }

    private static Map<String, ObjectNode> copyObjectMap(Map<String, ObjectNode> source) {
        Map<String, ObjectNode> copy = new HashMap<>();
        source.forEach((k, v) -> copy.put(k, v.deepCopy()));
        return copy;
    }

    private static final class SuspendForApprovalSignal extends RuntimeException {
        private final ApprovalSuspension suspension;
        SuspendForApprovalSignal(ApprovalSuspension suspension) { this.suspension = suspension; }
        ApprovalSuspension suspension() { return suspension; }
    }

    private static final class ForceFinalAnswerSignal extends RuntimeException {
        private final String plan;
        ForceFinalAnswerSignal(String plan) { this.plan = plan; }
        String plan() { return plan; }
    }

    private int outputCapForNativeTools(State state, List<LlmMessage> messages, int reserved, int desired,
            List<LlmToolDefinition> nativeTools) {
        state.boundary();
        int input = estimatedNativeInputTokens(messages, nativeTools);
        long available = (long) state.request.executionSnapshot().agent().maxTotalTokens()
                - state.usage().totalTokens() - input - reserved;
        long contextAvailable = (long) state.request.executionSnapshot().chatModel().contextWindow() - input;
        int result = (int) Math.min(desired, Math.min(available, contextAvailable));
        if (result < 1) throw tokenExhausted();
        return result;
    }

    private int estimatedNativeInputTokens(List<LlmMessage> messages, List<LlmToolDefinition> nativeTools) {
        int toolsTokens = nativeTools == null || nativeTools.isEmpty() ? 0
                : TaskTokenEstimator.textTokens(mapper.valueToTree(nativeTools).toString());
        return Math.addExact(TaskTokenEstimator.inputTokens(messages), toolsTokens);
    }

    private TaskTokenUsage measuredToolUsage(LlmToolChatResult result, List<LlmMessage> messages,
            List<LlmToolDefinition> nativeTools) {
        TaskTokenUsage known = knownUsage(result.usage());
        if (known != null) return known;
        StringBuilder outputText = new StringBuilder();
        if (result.content() != null) outputText.append(result.content());
        for (LlmToolCall call : result.toolCalls()) {
            outputText.append(call.name()).append(call.rawArguments());
        }
        return new TaskTokenUsage(estimatedNativeInputTokens(messages, nativeTools),
                TaskTokenEstimator.textTokens(outputText.toString()), TokenUsageQuality.ESTIMATED);
    }

    private int nativeResponseBytes(LlmToolChatResult result) {
        int bytes = result.content() == null ? 0 : result.content().getBytes(StandardCharsets.UTF_8).length;
        for (LlmToolCall call : result.toolCalls()) {
            bytes += call.name().getBytes(StandardCharsets.UTF_8).length
                    + call.rawArguments().getBytes(StandardCharsets.UTF_8).length;
        }
        return bytes;
    }

    private int outputCap(State state, List<LlmMessage> messages, int reserved, int desired,
            LlmResponseSchema responseSchema) {
        int result = optionalOutputCap(state, messages, reserved, desired, responseSchema);
        if (result < 1) throw tokenExhausted();
        return result;
    }

    private int optionalOutputCap(State state, List<LlmMessage> messages, int reserved, int desired,
            LlmResponseSchema responseSchema) {
        state.boundary();
        int input = estimatedInputTokens(messages, responseSchema);
        long available = (long) state.request.executionSnapshot().agent().maxTotalTokens()
                - state.usage().totalTokens() - input - reserved;
        long contextAvailable = (long) state.request.executionSnapshot().chatModel().contextWindow() - input;
        return (int) Math.min(desired, Math.min(available, contextAvailable));
    }

    private int estimatedInputTokens(List<LlmMessage> messages, LlmResponseSchema responseSchema) {
        // Some providers include the schema in model input; reserve/account it conservatively.
        return Math.addExact(TaskTokenEstimator.inputTokens(messages), responseSchema == null ? 0
                : TaskTokenEstimator.textTokens(mapper.valueToTree(responseSchema).toString()));
    }

    private TaskTokenUsage measuredUsage(LlmChatResult result, List<LlmMessage> messages,
            LlmResponseSchema responseSchema) {
        TaskTokenUsage known = knownUsage(result.usage());
        if (known != null) return known;
        return new TaskTokenUsage(estimatedInputTokens(messages, responseSchema),
                TaskTokenEstimator.textTokens(result.content()), TokenUsageQuality.ESTIMATED);
    }

    private TaskTokenUsage knownUsage(LlmTokenUsage usage) {
        if (usage != null && usage.known()) {
            if ((long) usage.inputTokens() + usage.outputTokens() != usage.totalTokens()) {
                int total = Math.max(usage.totalTokens(), Math.addExact(usage.inputTokens(), usage.outputTokens()));
                return new TaskTokenUsage(usage.inputTokens(), total - usage.inputTokens(), TokenUsageQuality.ESTIMATED);
            }
            return new TaskTokenUsage(usage.inputTokens(), usage.outputTokens(), TokenUsageQuality.EXACT);
        }
        return null;
    }

    private String safeDecision(AgentDecision decision) {
        ObjectNode value = mapper.createObjectNode();
        if (decision instanceof ToolCallDecision call) {
            value.put("type", "CALL_TOOL").put("toolCode", call.toolCode());
            value.set("arguments", call.arguments());
        } else {
            value.put("type", "FINISH");
        }
        return value.toString();
    }

    private void validateCitations(String answer, SnapshotRagResult rag) {
        Set<String> allowed = new TreeSet<>();
        rag.hits().forEach(hit -> allowed.add(hit.citationId()));
        var matcher = CITATION_LIKE.matcher(answer);
        while (matcher.find()) {
            var strict = CITATION.matcher(matcher.group());
            if (!strict.matches() || !allowed.contains(strict.group(1))) {
                throw new TaskExecutionAbort("AGENT_INVALID_CITATION", "Final answer contains an unknown citation");
            }
        }
    }

    private ArrayNode citations(String answer, SnapshotRagResult rag) {
        Set<String> used = new LinkedHashSet<>();
        var matcher = CITATION.matcher(answer);
        while (matcher.find()) used.add(matcher.group(1));
        ArrayNode citations = mapper.createArrayNode();
        rag.hits().stream().filter(hit -> used.contains(hit.citationId())).forEach(hit -> citations.addObject()
                .put("citationId", hit.citationId()).put("documentId", Long.toString(hit.documentIdSnapshot()))
                .put("chunkId", Long.toString(hit.chunkIdSnapshot())).put("vectorGeneration", hit.vectorGeneration()));
        return citations;
    }

    private void phase(State state, TaskPhase phase) {
        state.boundary();
        if (!lifecycle.changePhase(state.request.taskId(), phase)) {
            state.boundary();
            throw new TaskExecutionAbort("AGENT_TASK_UNAVAILABLE", "Task is no longer executable");
        }
    }

    private void validate(TaskExecutionRequest request) {
        var snapshot = request.executionSnapshot();
        var agent = snapshot.agent();
        var model = snapshot.chatModel();
        boolean legacy = "agent-task-snapshot-v1".equals(snapshot.snapshotVersion());
        boolean current = "agent-task-snapshot-v2".equals(snapshot.snapshotVersion());
        if ((!legacy && !current) || (current && snapshot.executionSettings() == null)
                || (legacy && snapshot.executionSettings() != null)
                || !"agent-decision-json-v1".equals(snapshot.runtime().decisionProtocolVersion())
                || !TaskPromptBuilder.supportsVersion(snapshot.runtime().promptRulesVersion())
                || !"openai-compatible-default".equals(model.profileCode())
                || !Long.toString(request.agentId()).equals(agent.agentId())
                || !"ACTIVE".equals(agent.status()) || agent.systemPrompt() == null || agent.systemPrompt().isBlank()
                || agent.maxDecisionTurns() < 1 || agent.maxToolCalls() < 0
                || agent.maxToolCalls() >= agent.maxDecisionTurns()
                || request.finalTokenReserve() < 1 || request.finalTokenReserve() >= agent.maxTotalTokens()
                || model.provider() == null || model.provider().isBlank() || model.model() == null || model.model().isBlank()
                || model.contextWindow() < 1 || model.temperature() == null || model.topP() == null) {
            throw new TaskExecutionAbort("AGENT_INVALID_SNAPSHOT", "Frozen task configuration is unsupported");
        }
        if (current) {
            var settings = snapshot.executionSettings();
            if (settings.finalMaxOutputTokens() < request.finalTokenReserve()
                    || settings.finalMaxOutputTokens() > 16384
                    || settings.decisionMaxOutputTokens() < 1 || settings.decisionMaxOutputTokens() > 16384
                    || settings.modelCallTimeoutSeconds() < 1 || settings.modelCallTimeoutSeconds() > 600
                    || !Set.of("PROMPT_ONLY", "JSON_OBJECT", "JSON_SCHEMA").contains(settings.decisionResponseFormat())
                    || !Set.of("PROVIDER_DEFAULT", "DISABLED").contains(settings.thinkingMode())
                    || (settings.decisionProtocolMode() != null
                            && !Set.of(AgentExecutionSettingsPolicy.STRICT_JSON,
                                    AgentExecutionSettingsPolicy.NATIVE_TOOL_CALL)
                                    .contains(settings.decisionProtocolMode()))
                    || (settings.retrievalMode() != null
                            && !com.agentflow.agent.rag.RetrievalMode.isValid(settings.retrievalMode()))
                    || !"agent-execution-policy-v1".equals(settings.policyVersion())) {
                throw new TaskExecutionAbort("AGENT_INVALID_SNAPSHOT", "Frozen execution settings are unsupported");
            }
        }
        var conversation = snapshot.conversationContext();
        if (conversation != null) {
            if (!"conversation-window-v1".equals(conversation.windowPolicyVersion())
                    || conversation.turnIndex() < 1
                    || conversation.maxHistoryTurns() < 1
                    || conversation.maxHistoryTokens() < 1
                    || conversation.omittedTurnCount() < 0
                    || conversation.historyTurns().stream().anyMatch(turn ->
                            turn.turnIndex() < 1 || turn.turnIndex() >= conversation.turnIndex())) {
                throw new TaskExecutionAbort("AGENT_INVALID_SNAPSHOT", "Frozen conversation context is unsupported");
            }
        }
        var retrieval = snapshot.retrieval();
        boolean retrievalModeValid = retrieval.retrievalMode() == null
                ? !retrieval.useRerank()
                : com.agentflow.agent.rag.RetrievalMode.isValid(retrieval.retrievalMode())
                        && (com.agentflow.agent.rag.RetrievalMode.HYBRID_RRF_RERANK.name()
                                .equals(retrieval.retrievalMode()) == retrieval.useRerank());
        if (retrieval.topK() < 1 || retrieval.topK() > 100 || retrieval.similarityThreshold() == null
                || retrieval.similarityThreshold().compareTo(java.math.BigDecimal.ONE.negate()) < 0
                || retrieval.similarityThreshold().compareTo(java.math.BigDecimal.ONE) > 0
                || !retrievalModeValid || retrieval.knowledgeBases().stream().anyMatch(kb ->
                        kb.embeddingProfileCode() == null || kb.embeddingProfileCode().isBlank())) {
            throw new TaskExecutionAbort("AGENT_INVALID_SNAPSHOT", "Frozen retrieval configuration is unsupported");
        }
        Set<String> codes = new TreeSet<>();
        Set<String> ids = new TreeSet<>();
        for (var tool : snapshot.tools()) {
            if (!codes.add(tool.toolCode()) || !ids.add(tool.toolId())) {
                throw new TaskExecutionAbort("AGENT_INVALID_SNAPSHOT", "Frozen task tools are ambiguous");
            }
            String toolType = tool.effectiveToolType();
            if (!"BUILTIN".equals(toolType) && !"MCP".equals(toolType)) {
                throw new TaskExecutionAbort("AGENT_INVALID_SNAPSHOT", "Frozen task tool type is unsupported");
            }
            if (!com.agentflow.tool.ToolSideEffectClass.isValid(tool.effectiveSideEffectClass())) {
                throw new TaskExecutionAbort("AGENT_INVALID_SNAPSHOT", "Frozen task tool sideEffectClass is unsupported");
            }
            if ("MCP".equals(toolType)) {
                long serverId;
                try {
                    serverId = Long.parseLong(tool.mcpServerId());
                } catch (NumberFormatException | NullPointerException ex) {
                    throw new TaskExecutionAbort(
                            "AGENT_INVALID_SNAPSHOT",
                            "Frozen task MCP tool identity is unsupported"
                    );
                }
                if (serverId <= 0 || tool.mcpServerCode() == null || tool.mcpServerCode().isBlank()) {
                    throw new TaskExecutionAbort(
                            "AGENT_INVALID_SNAPSHOT",
                            "Frozen task MCP tool identity is unsupported"
                    );
                }
            }
        }
    }

    private String duplicateKey(ToolCallDecision decision) {
        try {
            String canonical = canonical(decision.arguments()).toString();
            return decision.toolCode() + ":" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(canonical.getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private JsonNode canonical(JsonNode value) {
        if (value.isObject()) {
            ObjectNode sorted = mapper.createObjectNode();
            TreeSet<String> keys = new TreeSet<>();
            value.fieldNames().forEachRemaining(keys::add);
            keys.forEach(key -> sorted.set(key, canonical(value.get(key))));
            return sorted;
        }
        if (value.isArray()) {
            ArrayNode array = mapper.createArrayNode();
            value.forEach(item -> array.add(canonical(item)));
            return array;
        }
        return value;
    }

    private StepHandle startStep(State state, StepType type, String title) {
        state.activeStep = state.recorder.startStep(type, title);
        return state.activeStep;
    }

    private void failStep(State state, StepHandle step, TaskExecutionAbort abort) {
        state.recorder.failStep(step, abort.code(), abort.getMessage());
        state.activeStep = null;
    }

    private TaskExecutionOutcome failure(State state, TaskExecutionAbort abort) {
        if (state.activeStep != null && state.recorder != null) {
            try {
                failStep(state, state.activeStep, abort);
            } catch (RuntimeException ignored) {
                // Preserve already measured usage and the original diagnostic even if Trace is unavailable.
            }
        }
        if ("TASK_CANCELLED".equals(abort.code())) {
            return TaskExecutionOutcome.cancelled(state.turns, state.toolCalls, state.usage());
        }
        if ("TASK_TIMED_OUT".equals(abort.code())) {
            return TaskExecutionOutcome.timedOut(state.turns, state.toolCalls, state.usage());
        }
        return TaskExecutionOutcome.failed("AGENT_TOKEN_BUDGET_EXHAUSTED".equals(abort.code())
                        ? TaskTerminationReason.TOKEN_BUDGET_EXHAUSTED : TaskTerminationReason.SYSTEM_ERROR,
                abort.code(), abort.getMessage(), state.turns, state.toolCalls, state.usage());
    }

    private static TaskExecutionAbort asAbort(RuntimeException ex, String fallbackCode, String fallbackMessage) {
        if (ex instanceof TaskExecutionAbort abort) return abort;
        if (ex instanceof LlmGatewayException failure) {
            return switch (failure.failureType()) {
                case OUTPUT_LIMIT -> new TaskExecutionAbort("AGENT_LLM_OUTPUT_LIMIT",
                        "Model reached its output limit before completing a response");
                case EMPTY_RESPONSE -> new TaskExecutionAbort("AGENT_LLM_EMPTY_RESPONSE",
                        "Model returned no usable response content");
                case TIMEOUT -> new TaskExecutionAbort("AGENT_LLM_TIMEOUT", "Model call exceeded its time limit");
                case PROVIDER_REJECTED -> new TaskExecutionAbort("AGENT_LLM_REJECTED", "Model service rejected the request");
                case STREAM_INTERRUPTED -> new TaskExecutionAbort("LLM_STREAM_INTERRUPTED",
                        "Model response stream was interrupted before completion");
                default -> new TaskExecutionAbort(fallbackCode, fallbackMessage);
            };
        }
        if (ex instanceof com.agentflow.agent.rag.SnapshotRagException ragFailure) {
            return new TaskExecutionAbort(ragFailure.errorCode(),
                    ragFailure.getMessage() == null || ragFailure.getMessage().isBlank()
                            ? fallbackMessage : ragFailure.getMessage());
        }
        if (ex instanceof com.agentflow.common.error.BusinessException business) {
            return new TaskExecutionAbort(business.getErrorCode().getCode(), "Task tool validation or execution failed");
        }
        if (ex instanceof com.agentflow.tool.ToolTaskExecutionException toolFailure) {
            return new TaskExecutionAbort(toolFailure.errorCode(), "Task tool validation or execution failed");
        }
        if (ex instanceof AgentExecutionException) {
            return new TaskExecutionAbort("AGENT_INVALID_DECISION", "Model decision is invalid");
        }
        return new TaskExecutionAbort(fallbackCode, fallbackMessage);
    }

    private static TaskExecutionAbort tokenExhausted() {
        return new TaskExecutionAbort("AGENT_TOKEN_BUDGET_EXHAUSTED", "Task token budget is exhausted");
    }

    private static TaskEventRecord event(TaskEventType type, ObjectNode data) {
        return new TaskEventRecord(type, data);
    }

    private static long elapsed(long start) { return Math.max(0, (System.nanoTime() - start) / 1_000_000); }
    private static String optional(String value, int limit) {
        return value == null || value.isBlank() ? null : value.substring(0, Math.min(value.length(), limit));
    }

    private final class State {
        private final TaskExecutionRequest request;
        private final ResolvedAgentExecutionSettings settings;
        private LlmResponseSchema decisionResponseSchema;
        private ExecutionRecorder recorder;
        private StepHandle activeStep;
        private int turns;
        private int toolCalls;
        private int inputTokens;
        private int outputTokens;
        private boolean exact;
        private boolean estimated;
        private final List<JsonNode> observations = new ArrayList<>();
        private final Map<String, Integer> duplicateCounts = new HashMap<>();
        private final Map<String, ObjectNode> cachedObservations = new HashMap<>();
        private final Set<String> rejectedActionKeys = new HashSet<>();

        State(TaskExecutionRequest request) {
            this.request = request;
            this.settings = request.executionSnapshot().executionSettings();
        }

        void restoreFrom(ApprovalResumeCheckpoint checkpoint) {
            this.turns = checkpoint.decisionTurnsUsed();
            this.toolCalls = checkpoint.toolCallsUsed();
            this.inputTokens = checkpoint.inputTokens();
            this.outputTokens = checkpoint.outputTokens();
            this.exact = checkpoint.exactUsage();
            this.estimated = checkpoint.estimatedUsage();
            this.observations.clear();
            checkpoint.observations().forEach(obs -> this.observations.add(obs.deepCopy()));
            this.duplicateCounts.clear();
            this.duplicateCounts.putAll(checkpoint.duplicateCounts());
            this.cachedObservations.clear();
            checkpoint.cachedObservations().forEach((k, v) -> this.cachedObservations.put(k, v.deepCopy()));
            this.rejectedActionKeys.clear();
            this.rejectedActionKeys.addAll(checkpoint.rejectedActionKeys());
        }
        void boundary() {
            if (request.cancellationProbe().isCancellationRequested()) {
                throw new TaskExecutionAbort("TASK_CANCELLED", "Task cancellation was requested");
            }
            if (!clock.instant().isBefore(request.deadlineAt())) {
                throw new TaskExecutionAbort("TASK_TIMED_OUT", "Task deadline was exceeded");
            }
        }
        void account(TaskTokenUsage usage) {
            inputTokens = Math.addExact(inputTokens, usage.inputTokens());
            outputTokens = Math.addExact(outputTokens, usage.outputTokens());
            exact |= usage.quality() == TokenUsageQuality.EXACT;
            estimated |= usage.quality() == TokenUsageQuality.ESTIMATED;
        }
        TaskTokenUsage usage() {
            return new TaskTokenUsage(inputTokens, outputTokens, exact && estimated ? TokenUsageQuality.MIXED
                    : exact ? TokenUsageQuality.EXACT : estimated ? TokenUsageQuality.ESTIMATED : TokenUsageQuality.UNKNOWN);
        }
    }
}
