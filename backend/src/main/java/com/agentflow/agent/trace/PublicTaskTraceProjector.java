package com.agentflow.agent.trace;

import com.agentflow.agent.task.dto.SafeTaskPayloadProjector;
import com.agentflow.agent.trace.dto.PublicTaskTraceResponse;
import com.agentflow.agent.trace.dto.TaskTraceView;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** Explicit snapshot allowlists and safe projection of the existing internal Trace DTO. */
@Component
public class PublicTaskTraceProjector {
    private final ObjectMapper objectMapper;
    private final SafeTaskPayloadProjector payloadProjector;

    public PublicTaskTraceProjector(ObjectMapper objectMapper, SafeTaskPayloadProjector payloadProjector) {
        this.objectMapper = objectMapper;
        this.payloadProjector = payloadProjector;
    }

    public List<PublicTaskTraceResponse.Step> steps(TaskTraceView trace) {
        return steps(trace, null);
    }

    public List<PublicTaskTraceResponse.Step> steps(TaskTraceView trace, JsonNode projectedSnapshot) {
        JsonNode safe = payloadProjector.project(objectMapper.valueToTree(trace.steps()));
        annotateToolCalls(safe, projectedSnapshot);
        for (JsonNode step : safe) {
            for (JsonNode call : step.path("llmCalls")) {
                ObjectNode request = pick(call.path("requestSnapshot"), "messages", "modelProvider", "modelName",
                        "provider", "model", "requestedModel", "temperature", "topP", "maxOutputTokens",
                        "responseSchema", "responseFormat", "thinkingMode", "timeoutSeconds",
                        "decisionProtocolMode", "tools", "parallelToolCalls");
                requireOptionalExactText(request, "responseFormat", "json_object");
                requireOptionalExactText(request, "thinkingMode", "disabled");
                if (request.has("decisionProtocolMode")) {
                    JsonNode mode = request.get("decisionProtocolMode");
                    if (!mode.isTextual()
                            || (!"STRICT_JSON".equals(mode.textValue())
                            && !"NATIVE_TOOL_CALL".equals(mode.textValue()))) {
                        throw new IllegalArgumentException(
                                "LLM request decisionProtocolMode must be STRICT_JSON or NATIVE_TOOL_CALL");
                    }
                }
                if (request.has("parallelToolCalls")) {
                    JsonNode parallel = request.get("parallelToolCalls");
                    if (!parallel.isBoolean() || parallel.booleanValue()) {
                        throw new IllegalArgumentException("LLM request parallelToolCalls must be false");
                    }
                }
                if (request.has("responseFormat") && request.has("responseSchema")) {
                    throw new IllegalArgumentException(
                            "LLM request responseFormat and responseSchema are mutually exclusive");
                }
                if (request.has("responseSchema")) {
                    request.set("responseSchema", pick(request.path("responseSchema"), "name", "schema"));
                }
                if (request.has("tools") && request.path("tools").isArray()) {
                    ArrayNode tools = objectMapper.createArrayNode();
                    for (JsonNode tool : request.path("tools")) {
                        tools.add(pick(tool, "name", "description", "inputSchema"));
                    }
                    request.set("tools", tools);
                }
                ArrayNode messages = objectMapper.createArrayNode();
                for (JsonNode message : request.path("messages")) {
                    messages.add(pick(message, "role", "content"));
                }
                request.set("messages", messages);
                ((ObjectNode) call).set("requestSnapshot", request);
            }
        }
        return objectMapper.convertValue(safe, new TypeReference<List<PublicTaskTraceResponse.Step>>() { });
    }

    public List<PublicTaskTraceResponse.PolicyCheck> policyChecks(TaskTraceView trace) {
        if (trace.policyChecks().isEmpty()) {
            return List.of();
        }
        return trace.policyChecks().stream()
                .map(check -> new PublicTaskTraceResponse.PolicyCheck(
                        Long.toString(check.id()),
                        Long.toString(check.stepId()),
                        Long.toString(check.toolId()),
                        check.toolCode(),
                        check.policyVersion(),
                        check.decision(),
                        check.policyCodes(),
                        payloadProjector.projectText(check.safeReason()),
                        check.inputFingerprint(),
                        check.createdAt()
                ))
                .toList();
    }

    public List<PublicTaskTraceResponse.Approval> approvals(TaskTraceView trace) {
        if (trace.approvals().isEmpty()) {
            return List.of();
        }
        return trace.approvals().stream()
                .map(approval -> new PublicTaskTraceResponse.Approval(
                        Long.toString(approval.id()),
                        Long.toString(approval.stepId()),
                        Long.toString(approval.toolId()),
                        approval.toolCode(),
                        approval.toolName(),
                        approval.sideEffectClass(),
                        payloadProjector.project(approval.argumentsSnapshot()),
                        approval.argumentsHash(),
                        Long.toString(approval.policyCheckLogId()),
                        approval.status(),
                        approval.decisionBy() == null ? null : Long.toString(approval.decisionBy()),
                        payloadProjector.projectText(approval.decisionComment()),
                        approval.decidedAt(),
                        approval.expiresAt(),
                        approval.createdAt(),
                        approval.updatedAt()
                ))
                .toList();
    }

    public JsonNode executionSnapshot(String serialized) {
        JsonNode snapshot = payloadProjector.parse(serialized);
        ObjectNode result = pick(snapshot, "snapshotVersion");
        result.set("agent", pick(snapshot.path("agent"), "agentId", "systemPrompt", "status",
                "maxDecisionTurns", "maxToolCalls", "maxTotalTokens", "timeoutSeconds"));
        result.set("runtime", pick(snapshot.path("runtime"), "decisionProtocolVersion",
                "promptRulesVersion", "applicationRevision"));
        result.set("chatModel", pick(snapshot.path("chatModel"), "profileCode", "provider", "model",
                "temperature", "topP", "contextWindow", "supportsUsage"));
        if (snapshot.path("executionSettings").isObject()) {
            ObjectNode settings = pick(snapshot.path("executionSettings"), "policyVersion", "decisionMaxOutputTokens",
                    "finalMaxOutputTokens", "decisionResponseFormat", "thinkingMode", "modelCallTimeoutSeconds",
                    "decisionProtocolMode", "retrievalMode", "finalStreamingEnabled", "decisionRepairEnabled");
            settings.set("sources", pick(snapshot.path("executionSettings").path("sources"),
                    "decisionMaxOutputTokens", "finalMaxOutputTokens", "decisionResponseFormat", "thinkingMode",
                    "modelCallTimeoutSeconds", "decisionProtocolMode", "retrievalMode", "finalStreamingEnabled",
                    "decisionRepairEnabled"));
            result.set("executionSettings", settings);
        }
        ObjectNode retrieval = pick(snapshot.path("retrieval"), "topK", "similarityThreshold", "useRerank", "retrievalMode");
        ArrayNode knowledgeBases = objectMapper.createArrayNode();
        for (JsonNode knowledgeBase : snapshot.path("retrieval").path("knowledgeBases")) {
            ObjectNode projected = pick(knowledgeBase, "knowledgeBaseId", "embeddingProfileCode", "chunkStrategyVersion");
            ArrayNode documents = objectMapper.createArrayNode();
            for (JsonNode document : knowledgeBase.path("documents")) {
                documents.add(pick(document, "documentId", "vectorGeneration"));
            }
            projected.set("documents", documents);
            knowledgeBases.add(projected);
        }
        retrieval.set("knowledgeBases", knowledgeBases);
        result.set("retrieval", retrieval);
        ArrayNode tools = objectMapper.createArrayNode();
        for (JsonNode tool : snapshot.path("tools")) {
            tools.add(pick(tool, "toolId", "toolCode", "name", "description", "inputSchema",
                    "inputSchemaHash", "implementationVersion", "timeoutMs",
                    "toolType", "mcpServerId", "mcpServerCode",
                    "sideEffectClass", "requiresConfirmation", "permissionLevel"));
        }
        result.set("tools", tools);
        if (snapshot.path("conversationContext").isObject()) {
            ObjectNode conversation = pick(snapshot.path("conversationContext"),
                    "conversationId", "turnIndex", "windowPolicyVersion",
                    "maxHistoryTurns", "maxHistoryTokens", "omittedTurnCount");
            ArrayNode historyTurns = objectMapper.createArrayNode();
            for (JsonNode turn : snapshot.path("conversationContext").path("historyTurns")) {
                historyTurns.add(pick(turn, "taskId", "turnIndex", "userInput", "finalAnswer"));
            }
            conversation.set("historyTurns", historyTurns);
            result.set("conversationContext", conversation);
        }
        return result;
    }

    private void annotateToolCalls(JsonNode safe, JsonNode projectedSnapshot) {
        Map<String, ToolMetadata> byId = new HashMap<>();
        Map<String, ToolMetadata> byCode = new HashMap<>();
        if (projectedSnapshot != null && projectedSnapshot.path("tools").isArray()) {
            for (JsonNode tool : projectedSnapshot.path("tools")) {
                String toolId = text(tool, "toolId");
                String toolCode = text(tool, "toolCode");
                ToolMetadata metadata = new ToolMetadata(
                        text(tool, "toolType"),
                        text(tool, "mcpServerCode")
                );
                if (toolId != null) {
                    byId.put(toolId, metadata);
                }
                if (toolCode != null) {
                    byCode.put(toolCode, metadata);
                }
            }
        }
        for (JsonNode step : safe) {
            for (JsonNode call : step.path("toolCalls")) {
                if (!call.isObject()) {
                    continue;
                }
                ObjectNode projectedCall = (ObjectNode) call;
                ToolMetadata metadata = null;
                String toolId = text(call, "toolId");
                if (toolId != null) {
                    metadata = byId.get(toolId);
                }
                if (metadata == null) {
                    String toolCode = text(call, "toolCode");
                    if (toolCode != null) {
                        metadata = byCode.get(toolCode);
                    }
                }
                String toolType = metadata != null
                        && metadata.toolType() != null
                        && !metadata.toolType().isBlank()
                        ? metadata.toolType()
                        : "BUILTIN";
                projectedCall.put("toolType", toolType);
                if (metadata != null
                        && metadata.mcpServerCode() != null
                        && !metadata.mcpServerCode().isBlank()) {
                    projectedCall.put("mcpServerCode", metadata.mcpServerCode());
                } else {
                    projectedCall.remove("mcpServerCode");
                }
            }
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.textValue() : null;
    }

    private record ToolMetadata(String toolType, String mcpServerCode) {
    }

    private ObjectNode pick(JsonNode source, String... fields) {
        ObjectNode result = objectMapper.createObjectNode();
        for (String field : fields) {
            if (source.has(field)) {
                result.set(field, source.get(field).deepCopy());
            }
        }
        return result;
    }

    private static void requireOptionalExactText(ObjectNode request, String field, String expected) {
        if (request.has(field)) {
            JsonNode value = request.get(field);
            if (!value.isTextual() || !expected.equals(value.textValue())) {
                throw new IllegalArgumentException("LLM request " + field + " must be " + expected);
            }
        }
    }
}
