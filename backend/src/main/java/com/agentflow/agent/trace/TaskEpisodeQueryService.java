package com.agentflow.agent.trace;

import com.agentflow.agent.configversion.ConfigCanonicalJson;
import com.agentflow.agent.task.dto.SafeTaskPayloadProjector;
import com.agentflow.agent.task.model.AgentTask;
import com.agentflow.agent.task.model.TaskStatus;
import com.agentflow.agent.task.repository.AgentTaskMapper;
import com.agentflow.agent.trace.dto.TaskEpisodeResponse;
import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** No runner, Agent lookup, model gateway, tool runtime, or persistence dependency. */
@Service
public class TaskEpisodeQueryService {
    public static final int MAX_RECORDS_PER_COLLECTION = 10_000;
    public static final int MAX_EXPORT_BYTES = 4 * 1024 * 1024;
    private static final Pattern RAW_CREDENTIAL = Pattern.compile(
            "(?i)\\bBearer\\s+[A-Za-z0-9._~+/=-]+|\\bsk-[A-Za-z0-9_-]{12,}|\\beyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+");
    private static final Pattern HIDDEN_THINKING = Pattern.compile("(?is)<(?:think|analysis|reasoning)>.*?(?:</(?:think|analysis|reasoning)>|$)");
    private static final Pattern ENV_CREDENTIAL = Pattern.compile("(?im)\\b(?:[A-Z0-9]+[_-])*(?:API[_-]?KEY|ACCESS[_-]?TOKEN|CLIENT[_-]?SECRET|PASSWORD)\\s*[:=][^\\r\\n]*");
    private final AgentTaskMapper tasks;
    private final EpisodeInventoryMapper inventory;
    private final TaskTraceQueryService traces;
    private final SafeTaskPayloadProjector payloads;
    private final ObjectMapper json;

    public TaskEpisodeQueryService(AgentTaskMapper tasks, EpisodeInventoryMapper inventory,
            TaskTraceQueryService traces, SafeTaskPayloadProjector payloads, ObjectMapper json) {
        this.tasks = tasks;
        this.inventory = inventory;
        this.traces = traces;
        this.payloads = payloads;
        this.json = json;
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW, readOnly = true,
            isolation = Isolation.REPEATABLE_READ)
    public TaskEpisodeResponse findOwnedEpisode(long ownerId, long taskId) {
        String status = inventory.ownedStatus(taskId, ownerId);
        if (status == null) throw new BusinessException(ErrorCode.COMMON_NOT_FOUND, "Agent task not found");
        if (!TaskStatus.valueOf(status).isTerminal()) {
            throw new BusinessException(ErrorCode.TASK_NOT_TERMINAL);
        }
        Map<String, Long> counts = inventory.counts(taskId);
        if (counts.values().stream().anyMatch(count -> count > MAX_RECORDS_PER_COLLECTION)) limit();
        if (inventory.sourceBytes(taskId) > MAX_EXPORT_BYTES) limit();
        AgentTask task = tasks.selectOwnedById(taskId, ownerId);
        JsonNode source = payloads.project(json.valueToTree(traces.projectPublicTrace(task)));
        source = sanitizeText(source);
        TaskEpisodeResponse response = new TaskEpisodeResponse("agent-episode-v1", Long.toString(taskId),
                "sha256:" + ConfigCanonicalJson.sha256(source), OffsetDateTime.now(ZoneOffset.UTC),
                completeness(task, source, counts), source);
        try {
            if (json.writeValueAsBytes(response).length > MAX_EXPORT_BYTES) limit();
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Cannot serialize Episode", ex);
        }
        return response;
    }

    private JsonNode completeness(AgentTask task, JsonNode source, Map<String, Long> counts) {
        ObjectNode result = json.createObjectNode();
        ArrayNode missing = result.putArray("missingSources");
        if (!source.path("executionSnapshot").hasNonNull("snapshotVersion")) missing.add("EXECUTION_SNAPSHOT_VERSION_MISSING");
        if (!source.path("task").hasNonNull("configuration")) missing.add("CONFIGURATION_PROVENANCE_MISSING");
        long next = 1;
        boolean eventsComplete = true;
        for (JsonNode event : source.path("events")) {
            if (event.path("sequenceNo").asLong() != next++) eventsComplete = false;
        }
        eventsComplete &= next - 1 == task.getLastEventSequence() && next > 1;
        if (!eventsComplete) missing.add("EVENT_SEQUENCE_GAP");
        if (source.path("steps").isEmpty() && task.getStartedAt() != null) missing.add("TRACE_RECORDS_UNAVAILABLE");
        int expectedStep = 0;
        boolean activeRecords = false;
        long decisions = 0, finals = 0;
        Map<String, Long> observed = new LinkedHashMap<>();
        observed.put("steps", (long) source.path("steps").size());
        observed.put("events", (long) source.path("events").size());
        if (counts.containsKey("policyChecks")) {
            observed.put("policyChecks", (long) source.path("policyChecks").size());
        }
        if (counts.containsKey("approvals")) {
            observed.put("approvals", (long) source.path("approvals").size());
        }
        for (String key : java.util.List.of("llmCalls", "ragRetrievals", "ragHits", "toolCalls")) observed.put(key, 0L);
        for (JsonNode step : source.path("steps")) {
            if (step.path("stepIndex").asInt() != expectedStep++) missing.add("STEP_SEQUENCE_GAP");
            activeRecords |= "RUNNING".equals(step.path("status").asText());
            for (String key : java.util.List.of("llmCalls", "ragRetrievals", "toolCalls")) {
                observed.compute(key, (ignored, count) -> count + step.path(key).size());
            }
            if ("SUCCESS".equals(step.path("status").asText())) {
                String expected = switch (step.path("stepType").asText()) {
                    case "PRE_RETRIEVAL" -> "ragRetrievals";
                    case "LLM_DECISION", "LLM_DECISION_REPAIR", "LLM_FINAL_GENERATION" -> "llmCalls";
                    case "TOOL_CALL" -> isCachedToolReuse(step) ? null : "toolCalls";
                    default -> null;
                };
                if (expected != null && step.path(expected).isEmpty()) missing.add("STEP_CALL_RECORDS_MISSING:" + step.path("id").asText());
            }
            for (JsonNode llm : step.path("llmCalls")) {
                if ("DECISION".equals(llm.path("callType").asText())) decisions++;
                if ("FINAL_GENERATION".equals(llm.path("callType").asText())) finals++;
            }
            for (JsonNode rag : step.path("ragRetrievals")) {
                observed.compute("ragHits", (ignored, count) -> count + rag.path("hits").size());
                if (rag.path("hits").size() != rag.path("validHitCount").asInt()) {
                    missing.add("RAG_HIT_RECORDS_MISSING:" + rag.path("id").asText());
                }
            }
            for (JsonNode tool : step.path("toolCalls")) {
                activeRecords |= "RUNNING".equals(tool.path("status").asText());
            }
        }
        observed.forEach((key, count) -> {
            if (!count.equals(counts.get(key))) missing.add("UNPROJECTED_RECORDS:" + key);
        });
        if (decisions < task.getDecisionTurnsUsed()) missing.add("DECISION_CALL_RECORDS_MISSING");
        if (counts.getOrDefault("toolCalls", 0L) < task.getToolCallsUsed()) missing.add("TOOL_CALL_RECORDS_MISSING");
        if ("COMPLETED".equals(task.getStatus()) && finals == 0) missing.add("FINAL_CALL_RECORDS_MISSING");
        if (activeRecords) missing.add("ACTIVE_RECORDS_ON_TERMINAL_TASK");
        JsonNode recovery = source.path("task").path("recovery");
        String record = recovery.path("recordCompleteness").asText("COMPLETE");
        String counters = recovery.path("counterCompleteness").asText("RECORDED_ONLY");
        String outcome = recovery.path("executionOutcome").asText("RECORDED_TERMINAL");
        if (!recovery.isMissingNode() && !"COMPLETE".equals(record)) missing.add("RECOVERY_EXECUTION_UNCONFIRMED");
        if (recovery.has("recordedLlmCalls") && recovery.path("recordedLlmCalls").asLong()
                > counts.getOrDefault("llmCalls", 0L)) missing.add("RECOVERY_LLM_RECORDS_MISSING");
        if (recovery.has("recordedToolCalls") && recovery.path("recordedToolCalls").asLong()
                > counts.getOrDefault("toolCalls", 0L)) missing.add("RECOVERY_TOOL_RECORDS_MISSING");
        result.put("status", missing.isEmpty() ? "COMPLETE" : "PARTIAL");
        result.put("eventSequenceComplete", eventsComplete);
        result.put("executionOutcome", outcome);
        result.put("recordCompleteness", missing.isEmpty() ? record : "INCOMPLETE");
        result.put("counterCompleteness", counters);
        result.set("counts", json.valueToTree(counts));
        // Recovery completedAt is local settlement time, not an observed execution stop.
        if (!recovery.isMissingNode() || task.getStartedAt() == null || task.getCompletedAt() == null) {
            result.putNull("executionLatencyMs");
            result.put("executionLatencyReason", !recovery.isMissingNode()
                    ? "RECOVERY_SETTLEMENT_NOT_EXECUTION_DURATION" : "EXECUTION_TIMESTAMPS_MISSING");
        } else {
            result.put("executionLatencyMs", Duration.between(task.getStartedAt(), task.getCompletedAt()).toMillis());
            result.putNull("executionLatencyReason");
        }
        return result;
    }

    private static boolean isCachedToolReuse(JsonNode step) {
        JsonNode reused = step.path("summary").path("reused");
        return reused.isBoolean() && reused.booleanValue();
    }

    private JsonNode sanitizeText(JsonNode node) {
        if (node.isObject()) {
            ObjectNode result = json.createObjectNode();
            node.properties().forEach(field -> {
                String key = field.getKey().toLowerCase(Locale.ROOT).replace("_", "").replace("-", "");
                if (key.endsWith("apikey") || key.endsWith("accesstoken") || key.endsWith("clientsecret")) {
                    result.put(field.getKey(), "[REDACTED]");
                } else result.set(field.getKey(), sanitizeText(field.getValue()));
            });
            return result;
        }
        if (node.isArray()) {
            ArrayNode result = json.createArrayNode(); node.forEach(value -> result.add(sanitizeText(value))); return result;
        }
        if (node.isTextual()) {
            String text = node.textValue();
            if (text.stripLeading().startsWith("{") || text.stripLeading().startsWith("[")) {
                try {
                    JsonNode embedded = json.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(text);
                    if (embedded != null && embedded.isContainerNode()) {
                        return json.getNodeFactory().textNode(sanitizeText(embedded).toString());
                    }
                } catch (JsonProcessingException ignored) { /* Ordinary prose beginning with a brace. */ }
            }
            return json.getNodeFactory().textNode(ENV_CREDENTIAL.matcher(RAW_CREDENTIAL.matcher(
                    HIDDEN_THINKING.matcher(text).replaceAll("[REDACTED]")).replaceAll("[REDACTED]")).replaceAll("[REDACTED]"));
        }
        return node.deepCopy();
    }

    private static void limit() { throw new BusinessException(ErrorCode.EPISODE_EXPORT_LIMIT_EXCEEDED); }
}
