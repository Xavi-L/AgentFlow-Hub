package com.agentflow.agent.engine;

import com.agentflow.agent.settings.AgentExecutionSettingsPolicy;
import com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot;
import com.agentflow.infra.llm.LlmToolCall;
import com.agentflow.infra.llm.LlmToolChatResult;
import com.agentflow.infra.llm.LlmToolDefinition;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Adapts native provider tool_calls responses into the platform's single canonical
 * {@link AgentDecision} model without enabling framework automatic tool execution.
 */
@Component
public final class NativeToolCallDecisionAdapter {
    private static final String DEFAULT_ANSWER_PLAN =
            "Answer from the available evidence and state any limitations";
    private static final int MAX_ANSWER_PLAN_CHARS = 2048;
    private static final Pattern HIDDEN_THINKING = Pattern.compile(
            "(?is)<(?:think|analysis|reasoning)>.*?(?:</(?:think|analysis|reasoning)>|$)"
    );

    private final ObjectMapper objectMapper;

    public NativeToolCallDecisionAdapter(ObjectMapper objectMapper) {
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
    }

    /** Projects frozen BUILTIN and MCP snapshot tools into credential-free function definitions. */
    public List<LlmToolDefinition> projectTools(List<AgentTaskExecutionSnapshot.ToolSnapshot> tools) {
        if (tools == null || tools.isEmpty()) {
            return List.of();
        }
        return tools.stream()
                .map(tool -> new LlmToolDefinition(
                        tool.toolCode(),
                        tool.description(),
                        tool.inputSchema()
                ))
                .toList();
    }

    /**
     * Normalizes one native tool-calling response into a single {@link ToolCallDecision}
     * or {@link FinalAnswerDecision}. Multiple tool calls, unbound tools, or non-object/malformed
     * arguments are rejected as {@code AGENT_INVALID_DECISION}.
     */
    public AgentDecision toDecision(LlmToolChatResult response, List<AgentToolSpec> availableTools) {
        if (response == null || availableTools == null) {
            throw invalidDecision();
        }
        List<LlmToolCall> calls = response.toolCalls();
        if (calls.size() > 1) {
            throw invalidDecision();
        }
        if (calls.size() == 1) {
            return parseSingleToolCall(calls.getFirst(), availableTools);
        }
        if ("tool_calls".equalsIgnoreCase(response.finishReason())) {
            throw invalidDecision();
        }
        String content = response.content();
        if (content == null || content.isBlank()) {
            throw invalidDecision();
        }
        String cleaned = HIDDEN_THINKING.matcher(content).replaceAll("").trim();
        String plan = cleaned.isEmpty() ? DEFAULT_ANSWER_PLAN : truncateChars(cleaned, MAX_ANSWER_PLAN_CHARS);
        return new FinalAnswerDecision(plan);
    }

    /** Produces a sanitized structured JSON summary for llm_call_log.response without hidden CoT. */
    public String safeTraceResponse(AgentDecision decision, LlmToolChatResult response) {
        ObjectNode root = objectMapper.createObjectNode();
        root.put("decisionProtocolMode", AgentExecutionSettingsPolicy.NATIVE_TOOL_CALL);
        if (decision instanceof ToolCallDecision call) {
            root.put("type", "CALL_TOOL");
            root.put("toolCode", call.toolCode());
            root.set("arguments", call.arguments());
            ArrayNode toolCalls = root.putArray("toolCalls");
            ObjectNode entry = toolCalls.addObject();
            if (response != null && !response.toolCalls().isEmpty() && response.toolCalls().getFirst().id() != null) {
                entry.put("id", response.toolCalls().getFirst().id());
            }
            entry.put("name", call.toolCode());
            entry.set("arguments", call.arguments());
        } else {
            root.put("type", "FINISH");
            root.putArray("toolCalls");
        }
        return root.toString();
    }

    private ToolCallDecision parseSingleToolCall(LlmToolCall call, List<AgentToolSpec> availableTools) {
        if (call == null || call.name() == null || call.name().isBlank()) {
            throw invalidDecision();
        }
        Map<String, AgentToolSpec> toolsByCode = new HashMap<>();
        for (AgentToolSpec tool : availableTools) {
            if (tool == null || toolsByCode.putIfAbsent(tool.toolCode(), tool) != null) {
                throw invalidDecision();
            }
        }
        AgentToolSpec selected = toolsByCode.get(call.name());
        if (selected == null) {
            throw invalidDecision();
        }
        JsonNode arguments = parseArgumentsObject(call.rawArguments());
        return new ToolCallDecision(
                selected.toolId(),
                selected.toolCode(),
                arguments,
                "Native tool call: " + selected.toolCode()
        );
    }

    private JsonNode parseArgumentsObject(String rawArguments) {
        if (rawArguments == null || rawArguments.isBlank()) {
            throw invalidDecision();
        }
        try (JsonParser parser = objectMapper.getFactory().createParser(rawArguments)) {
            parser.enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
            JsonNode root = objectMapper.readTree(parser);
            if (root == null || !root.isObject() || parser.nextToken() != null) {
                throw invalidDecision();
            }
            return root;
        } catch (IOException | RuntimeException ignored) {
            throw invalidDecision();
        }
    }

    private static String truncateChars(String value, int maxChars) {
        if (value.length() <= maxChars) {
            return value;
        }
        int end = maxChars;
        if (Character.isHighSurrogate(value.charAt(end - 1))) {
            end--;
        }
        return value.substring(0, end);
    }

    private static AgentExecutionException invalidDecision() {
        return new AgentExecutionException(
                AgentFailureType.INVALID_DECISION,
                "Model decision is invalid"
        );
    }
}
