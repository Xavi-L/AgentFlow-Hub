package com.agentflow.agent.trace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.agentflow.agent.task.dto.SafeTaskEventProjector;
import com.agentflow.agent.task.dto.SafeTaskPayloadProjector;
import com.agentflow.agent.task.model.AgentTaskEvent;
import com.agentflow.agent.trace.dto.TaskTraceView;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.time.OffsetDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PublicTaskTraceProjectorTest {
    private final ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();
    private final SafeTaskPayloadProjector payloads = new SafeTaskPayloadProjector(objectMapper);
    private final PublicTaskTraceProjector traces = new PublicTaskTraceProjector(objectMapper, payloads);

    @Test
    void exposesFrozenExecutionSettingsWithoutInventingLegacyValuesOrLeakingUnknownFields() {
        JsonNode projected = traces.executionSnapshot("""
                {"snapshotVersion":"agent-task-snapshot-v2","executionSettings":{
                  "policyVersion":"agent-execution-policy-v1","decisionMaxOutputTokens":2048,
                  "finalMaxOutputTokens":2000,"decisionResponseFormat":"JSON_OBJECT",
                  "thinkingMode":"DISABLED","modelCallTimeoutSeconds":120,
                  "endpoint":"http://private","sources":{"decisionMaxOutputTokens":"AGENT_OVERRIDE",
                    "modelCallTimeoutSeconds":"DEPLOYMENT_DEFAULT","secret":"private"}}}
                """);
        assertThat(projected.path("executionSettings").path("modelCallTimeoutSeconds").asInt()).isEqualTo(120);
        assertThat(projected.path("executionSettings").path("sources").path("decisionMaxOutputTokens").asText())
                .isEqualTo("AGENT_OVERRIDE");
        assertThat(projected.toString()).doesNotContain("private", "endpoint", "secret");
        assertThat(traces.executionSnapshot("{\"snapshotVersion\":\"agent-task-snapshot-v1\"}")
                .has("executionSettings")).isFalse();
    }

    @Test
    void shouldMaskNestedSecretsAndStringifyBusinessIdsWithoutChangingUsageCounters() {
        JsonNode result = payloads.parse("""
                {"stepId":9007199254740993,"chunk_id":9007199254740994,"documentIdSnapshot":91,
                 "knowledgeBaseIds":[92,93],"totalTokens":120,"maxOutputTokens":300,
                 "sequenceNo":8,"vectorGeneration":2,"valid":1,
                 "nested":{"api_key":"key","Reasoning_Content":"private","base-url":"https://private"},
                 "responseText":"{\\"toolId\\":94,\\"analysis\\":\\"private\\",\\"result\\":\\"ok\\"}"}
                """);
        assertThat(result.path("stepId").textValue()).isEqualTo("9007199254740993");
        assertThat(result.path("chunk_id").textValue()).isEqualTo("9007199254740994");
        assertThat(result.path("documentIdSnapshot").textValue()).isEqualTo("91");
        assertThat(result.path("knowledgeBaseIds").get(0).textValue()).isEqualTo("92");
        assertThat(result.path("totalTokens").isInt()).isTrue();
        assertThat(result.path("sequenceNo").isInt()).isTrue();
        assertThat(result.path("vectorGeneration").isInt()).isTrue();
        assertThat(result.path("valid").isInt()).isTrue();
        assertThat(result.toString()).doesNotContain("private");
        assertThat(payloads.parse(result.path("responseText").textValue()).path("toolId").textValue())
                .isEqualTo("94");
        assertThatThrownBy(() -> payloads.parse("{} trailing"))
                .isInstanceOf(IllegalStateException.class);
        assertThat(payloads.projectErrorMessage("Failed to connect https://internal.example/v1"))
                .isEqualTo("Failed to connect [REDACTED]");
        JsonNode diagnostics = payloads.parse("""
                {"nested":{"errorMessage":"Failed jdbc:postgresql://internal/db"},
                 "sourceUrl":"https://public.example/source"}
                """);
        assertThat(diagnostics.path("nested").path("errorMessage").textValue())
                .isEqualTo("Failed [REDACTED]");
        assertThat(diagnostics.path("sourceUrl").textValue()).isEqualTo("https://public.example/source");
    }

    @Test
    void shouldAllowlistSnapshotStructureIncludingNestedRuntimeAndToolConfiguration() {
        JsonNode result = traces.executionSnapshot("""
                {"snapshotVersion":"v1","unexpectedRoot":"private",
                 "agent":{"agentId":91,"systemPrompt":"Use evidence","apiKey":"private"},
                 "runtime":{"decisionProtocolVersion":"v1","applicationRevision":"rev","config":{"secret":"private"}},
                 "chatModel":{"profileCode":"test","model":"model","endpoint":"https://private","credentials":"private"},
                 "retrieval":{"topK":3,"knowledgeBases":[{"knowledgeBaseId":92,"documents":[{"documentId":93,"vectorGeneration":4,"storageObjectKey":"private"}]}]},
                 "tools":[{"toolId":94,"toolCode":"query","config":{"endpoint":"https://private"},"inputSchema":{"type":"object","apiKey":"private"}}]}
                """);
        assertThat(result.path("agent").path("agentId").textValue()).isEqualTo("91");
        assertThat(result.path("retrieval").path("knowledgeBases").get(0).path("documents")
                .get(0).path("documentId").textValue()).isEqualTo("93");
        assertThat(result.path("tools").get(0).path("toolId").textValue()).isEqualTo("94");
        assertThat(result.path("runtime").has("config")).isFalse();
        assertThat(result.path("chatModel").has("endpoint")).isFalse();
        assertThat(result.path("tools").get(0).has("config")).isFalse();
        assertThat(result.toString()).doesNotContain("private", "unexpectedRoot", "storageObjectKey");
    }

    @Test
    void shouldExposeImmutableTypedStepsWithStringIdsAndAllowlistedLlmRequests() {
        ObjectNode request = objectMapper.createObjectNode();
        request.putArray("messages").addObject().put("role", "USER").put("content", "question")
                .put("internalMetadata", "private");
        request.put("customProviderConfig", "private");
        var call = new TaskTraceView.LlmCall(9007199254740993L, "DECISION", "test", "model", "model",
                request, "{\"action\":\"FINISH\",\"reasoning\":\"private\"}", "stop", "provider-id",
                5, 3, 8, "REPORTED", 2, "SUCCESS", null, null, OffsetDateTime.now());
        var step = new TaskTraceView.Step(9007199254740994L, 0, "LLM_DECISION", "SUCCESS", "Decision",
                objectMapper.createObjectNode().put("stepId", 9007199254740994L), null, null,
                OffsetDateTime.now(), OffsetDateTime.now(), 2L, OffsetDateTime.now(), List.of(call),
                List.of(), List.of());
        var result = traces.steps(new TaskTraceView(91, "RUNNING", List.of(step)));
        assertThat(result.getFirst().id()).isEqualTo("9007199254740994");
        assertThat(result.getFirst().llmCalls().getFirst().id()).isEqualTo("9007199254740993");
        assertThat(result.getFirst().llmCalls().getFirst().requestSnapshot().toString()).doesNotContain("private");
        assertThat(result.getFirst().llmCalls().getFirst().requestSnapshot().has("responseFormat")).isFalse();
        assertThat(result.getFirst().llmCalls().getFirst().requestSnapshot().has("thinkingMode")).isFalse();
        assertThat(result.getFirst().llmCalls().getFirst().responseText()).doesNotContain("private");
        assertThat(result.getFirst().summary().path("stepId").textValue()).isEqualTo("9007199254740994");
        ((ObjectNode) result.getFirst().summary()).put("mutated", true);
        assertThat(result.getFirst().summary().has("mutated")).isFalse();
    }

    @Test
    void shouldPublishTheSafeNamedResponseSchemaWithoutAdditionalWrapperConfiguration() throws Exception {
        ObjectNode request = objectMapper.createObjectNode();
        request.putArray("messages").addObject().put("role", "USER").put("content", "question");
        request.set("responseSchema", objectMapper.readTree("""
                {"name":"agent_decision-v1","schema":{"type":"object","additionalProperties":false,
                  "properties":{"type":{"enum":["CALL_TOOL","FINISH"]}},
                  "metadata":{"secret":"schema-private","items":[{"api_key":"nested-private"}]}},
                 "providerConfiguration":"wrapper-private"}
                """));
        JsonNode original = request.deepCopy();
        var call = new TaskTraceView.LlmCall(101L, "DECISION", "openai-compatible", "model", "model",
                request, "{\"type\":\"FINISH\"}", "stop", "provider-id",
                5, 3, 8, "EXACT", 2, "SUCCESS", null, null, OffsetDateTime.now());
        var step = new TaskTraceView.Step(102L, 0, "LLM_DECISION", "SUCCESS", "Decision",
                objectMapper.createObjectNode(), null, null, OffsetDateTime.now(), OffsetDateTime.now(),
                2L, OffsetDateTime.now(), List.of(call), List.of(), List.of());

        var projectedCall = traces.steps(new TaskTraceView(91, "RUNNING", List.of(step)))
                .getFirst().llmCalls().getFirst();
        JsonNode responseSchema = projectedCall.requestSnapshot().path("responseSchema");
        assertThat(responseSchema.size()).isEqualTo(2);
        assertThat(responseSchema.path("name").textValue()).isEqualTo("agent_decision-v1");
        assertThat(responseSchema.path("schema").path("properties").path("type").path("enum").get(0).textValue())
                .isEqualTo("CALL_TOOL");
        assertThat(responseSchema.path("schema").path("additionalProperties").booleanValue()).isFalse();
        assertThat(responseSchema.path("schema").path("metadata").path("secret").textValue()).isEqualTo("[REDACTED]");
        assertThat(responseSchema.path("schema").path("metadata").path("items").get(0).path("api_key").textValue())
                .isEqualTo("[REDACTED]");
        assertThat(responseSchema.toString()).doesNotContain("private", "providerConfiguration");
        ((ObjectNode) responseSchema).put("name", "changed");
        assertThat(projectedCall.requestSnapshot().path("responseSchema").path("name").textValue())
                .isEqualTo("agent_decision-v1");
        assertThat(request).isEqualTo(original);
    }

    @Test
    void shouldExposeJsonObjectAndDisabledThinkingWithoutExposingNestedThinkingContent() {
        ObjectNode request = objectMapper.createObjectNode();
        request.putArray("messages").addObject().put("role", "USER").put("content",
                "{\"result\":\"ok\",\"nested\":[{\"thinking\":\"private\",\"api_key\":\"secret-key\"}]}");
        request.put("responseFormat", "json_object").put("thinkingMode", "disabled");
        request.putObject("providerConfiguration").put("thinking", "private");
        JsonNode original = request.deepCopy();

        JsonNode safe = projectRequest(request, "DECISION");

        assertThat(safe.path("responseFormat").textValue()).isEqualTo("json_object");
        assertThat(safe.path("thinkingMode").textValue()).isEqualTo("disabled");
        assertThat(safe.has("responseSchema")).isFalse();
        assertThat(safe.toString()).doesNotContain("private", "secret-key", "providerConfiguration");
        assertThat(request).isEqualTo(original);

        request.remove("responseFormat");
        JsonNode finalRequest = projectRequest(request, "FINAL_GENERATION");
        assertThat(finalRequest.path("thinkingMode").textValue()).isEqualTo("disabled");
        assertThat(finalRequest.has("responseFormat")).isFalse();
        assertThat(finalRequest.has("responseSchema")).isFalse();
    }

    @ParameterizedTest
    @ValueSource(strings = {"responseFormat", "thinkingMode"})
    void shouldRejectMalformedFormatAndThinkingValuesInStoredRequests(String field) throws Exception {
        for (String invalid : List.of("null", "{}", "[]", "true", "7", "\"\"", "\"enabled\"",
                "\"JSON_OBJECT\"", "\"DISABLED\"", "\"disabled \"", "\"json_schema\"")) {
            ObjectNode request = objectMapper.createObjectNode();
            request.putArray("messages").addObject().put("role", "USER").put("content", "question");
            request.set(field, objectMapper.readTree(invalid));
            assertThatThrownBy(() -> projectRequest(request, "DECISION"))
                    .as("%s=%s", field, invalid).isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void shouldRejectConflictingResponseFormatsInStoredRequests() {
        ObjectNode request = objectMapper.createObjectNode();
        request.putArray("messages").addObject().put("role", "USER").put("content", "question");
        request.put("responseFormat", "json_object");
        request.putObject("responseSchema").put("name", "decision").putObject("schema");

        assertThatThrownBy(() -> projectRequest(request, "DECISION"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("LLM request responseFormat and responseSchema are mutually exclusive");
    }

    @Test
    void shouldKeepAnswerChunksExactlyConsistentWithFinalAnswerWhileMaskingEventMetadata() throws Exception {
        var events = new SafeTaskEventProjector(payloads, objectMapper);
        List<String> chunks = List.of("{\"password\":\"example\",\"id\":91}", "\napi_key=example", "{\"part\":", "\"value\"}");
        StringBuilder answer = new StringBuilder();
        for (String chunk : chunks) {
            AgentTaskEvent event = new AgentTaskEvent();
            event.setId(9007199254740993L);
            event.setTaskId(91L);
            event.setSequenceNo(2L);
            event.setEventType("ANSWER_CHUNK");
            event.setPayload(objectMapper.writeValueAsString(objectMapper.createObjectNode()
                    .put("text", chunk).put("chunkIndex", 0).put("stepId", 92L).put("apiKey", "secret-value")));
            var result = events.toResponse(event);
            answer.append(result.payload().path("text").textValue());
            assertThat(result.id()).isEqualTo("9007199254740993");
            assertThat(result.payload().has("stepId")).isFalse();
            assertThat(result.payload().has("apiKey")).isFalse();
        }
        assertThat(answer.toString()).isEqualTo(String.join("", chunks));
    }

    @Test
    void shouldPreserveMcpMetadataWhileStrippingEndpointAndSecretFromExecutionSnapshot() {
        JsonNode projected = traces.executionSnapshot("""
                {"snapshotVersion":"agent-task-snapshot-v2","tools":[{
                  "toolId":5001,"toolCode":"mcp__v10a-demo__payment_channel_status_query",
                  "name":"Payment","description":"Query payment channel","inputSchema":{"type":"object"},
                  "inputSchemaHash":"hash","implementationVersion":"mcp-v1-abc","timeoutMs":5000,
                  "toolType":"MCP","mcpServerId":9001,"mcpServerCode":"v10a-demo",
                  "endpointUrl":"https://internal.example/mcp","secretRef":"private-secret",
                  "authType":"BEARER_TOKEN","authHeaderName":"Authorization",
                  "config":{"endpoint":"https://private"}}]}
                """);
        JsonNode tool = projected.path("tools").get(0);
        assertThat(tool.path("toolType").asText()).isEqualTo("MCP");
        assertThat(tool.path("mcpServerId").isTextual()).isTrue();
        assertThat(tool.path("mcpServerId").asText()).isEqualTo("9001");
        assertThat(tool.path("mcpServerCode").asText()).isEqualTo("v10a-demo");
        assertThat(tool.has("endpointUrl")).isFalse();
        assertThat(tool.has("secretRef")).isFalse();
        assertThat(tool.has("authType")).isFalse();
        assertThat(tool.has("authHeaderName")).isFalse();
        assertThat(tool.has("config")).isFalse();
        assertThat(projected.toString()).doesNotContain("private-secret", "internal.example", "Authorization");
    }

    @Test
    void shouldAnnotateMcpAndBuiltinToolCallsFromTheProjectedSnapshot() {
        JsonNode projected = traces.executionSnapshot("""
                {"snapshotVersion":"agent-task-snapshot-v2","tools":[
                  {"toolId":5001,"toolCode":"mcp__v10a-demo__payment_channel_status_query",
                   "toolType":"MCP","mcpServerCode":"v10a-demo"},
                  {"toolId":270000000000000001,"toolCode":"order_query","toolType":"BUILTIN"}]}
                """);
        var result = traces.steps(new TaskTraceView(91, "RUNNING", List.of(stepWithToolCalls(
                toolCall(1L, 5001L, "mcp__v10a-demo__payment_channel_status_query"),
                toolCall(2L, 270000000000000001L, "order_query")))), projected);

        var calls = result.getFirst().toolCalls();
        assertThat(calls.get(0).toolType()).isEqualTo("MCP");
        assertThat(calls.get(0).mcpServerCode()).isEqualTo("v10a-demo");
        assertThat(calls.get(1).toolType()).isEqualTo("BUILTIN");
        assertThat(calls.get(1).mcpServerCode()).isNull();
    }

    @Test
    void shouldDefaultLegacySnapshotsToBuiltinAndKeepLegacyExecutionSnapshotUnchanged() {
        String legacySerialized = """
                {"snapshotVersion":"agent-task-snapshot-v2","tools":[
                  {"toolId":270000000000000001,"toolCode":"order_query"}]}
                """;
        JsonNode legacySnapshot = traces.executionSnapshot(legacySerialized);
        assertThat(legacySnapshot.path("tools").get(0).has("toolType")).isFalse();
        assertThat(legacySnapshot.path("tools").get(0).has("mcpServerCode")).isFalse();

        var v2Result = traces.steps(new TaskTraceView(91, "RUNNING", List.of(stepWithToolCalls(
                toolCall(3L, 270000000000000001L, "order_query")))), legacySnapshot);
        var v2Call = v2Result.getFirst().toolCalls().getFirst();
        assertThat(v2Call.toolType()).isEqualTo("BUILTIN");
        assertThat(v2Call.mcpServerCode()).isNull();

        JsonNode v1Snapshot = traces.executionSnapshot("{\"snapshotVersion\":\"agent-task-snapshot-v1\"}");
        var v1Result = traces.steps(new TaskTraceView(91, "RUNNING", List.of(stepWithToolCalls(
                toolCall(4L, 270000000000000001L, "order_query")))), v1Snapshot);
        var v1Call = v1Result.getFirst().toolCalls().getFirst();
        assertThat(v1Call.toolType()).isEqualTo("BUILTIN");
        assertThat(v1Call.mcpServerCode()).isNull();
    }

    @Test
    void shouldRedactEndpointSecretAndAuthHeaderInPayloadProjectorAndSanitizer() throws Exception {
        JsonNode payload = payloads.parse("""
                {"endpointUrl":"https://internal.example/mcp","secretRef":"private-secret",
                 "authHeaderName":"Authorization","config":{"endpoint":"https://private"},
                 "toolType":"MCP","mcpServerCode":"v10a-demo"}
                """);
        assertThat(payload.path("endpointUrl").asText()).isEqualTo("[REDACTED]");
        assertThat(payload.path("secretRef").asText()).isEqualTo("[REDACTED]");
        assertThat(payload.path("authHeaderName").asText()).isEqualTo("[REDACTED]");
        assertThat(payload.path("config").path("endpoint").asText()).isEqualTo("[REDACTED]");
        assertThat(payload.path("toolType").asText()).isEqualTo("MCP");
        assertThat(payload.path("mcpServerCode").asText()).isEqualTo("v10a-demo");
        assertThat(payload.toString()).doesNotContain("private-secret", "internal.example", "Authorization");

        TracePayloadSanitizer sanitizer = new TracePayloadSanitizer(objectMapper, new TracePayloadProperties());
        JsonNode sanitized = sanitizer.sanitizeLargeObject(objectMapper.readTree("""
                {"endpointUrl":"https://internal.example/mcp","secretRef":"private-secret",
                 "authHeaderName":"Authorization","config":{"endpoint":"https://private"},
                 "toolType":"MCP","mcpServerCode":"v10a-demo"}
                """), "tool-config");
        assertThat(sanitized.path("endpointUrl").asText()).isEqualTo("[REDACTED]");
        assertThat(sanitized.path("secretRef").asText()).isEqualTo("[REDACTED]");
        assertThat(sanitized.path("authHeaderName").asText()).isEqualTo("[REDACTED]");
        assertThat(sanitized.path("config").path("endpoint").asText()).isEqualTo("[REDACTED]");
        assertThat(sanitized.path("toolType").asText()).isEqualTo("MCP");
        assertThat(sanitized.path("mcpServerCode").asText()).isEqualTo("v10a-demo");
    }

    @Test
    void shouldProjectDecisionProtocolModeAndSanitizedNativeToolsWithoutLeakingInternalFields() throws Exception {
        ObjectNode tool = objectMapper.createObjectNode();
        tool.put("name", "order_query");
        tool.put("description", "Lookup order");
        tool.putObject("inputSchema").put("type", "object");
        tool.put("endpointUrl", "https://internal.example/mcp");
        tool.put("secretRef", "secret-ref");
        ObjectNode request = objectMapper.createObjectNode();
        request.put("modelProvider", "openai-compatible");
        request.put("modelName", "glm-5.2");
        request.put("decisionProtocolMode", "NATIVE_TOOL_CALL");
        request.put("parallelToolCalls", false);
        request.putArray("tools").add(tool);
        request.putArray("messages").addObject().put("role", "USER").put("content", "Check order_1024");

        JsonNode projected = projectRequest(request, "DECISION");
        assertThat(projected.path("decisionProtocolMode").asText()).isEqualTo("NATIVE_TOOL_CALL");
        assertThat(projected.path("parallelToolCalls").asBoolean()).isFalse();
        assertThat(projected.path("tools")).hasSize(1);
        assertThat(projected.path("tools").get(0).path("name").asText()).isEqualTo("order_query");
        assertThat(projected.path("tools").get(0).has("endpointUrl")).isFalse();
        assertThat(projected.path("tools").get(0).has("secretRef")).isFalse();

        JsonNode snapshot = traces.executionSnapshot("""
                {
                  "snapshotVersion":"agent-task-snapshot-v2",
                  "agent":{"agentId":"1","systemPrompt":"p","status":"ACTIVE","maxDecisionTurns":6,"maxToolCalls":4,"maxTotalTokens":8000,"timeoutSeconds":120},
                  "runtime":{"decisionProtocolVersion":"agent-decision-json-v1","promptRulesVersion":"agent-runtime-rules-v2","applicationRevision":"rev"},
                  "chatModel":{"profileCode":"openai-compatible-default","provider":"openai-compatible","model":"glm-5.2","temperature":0.2,"topP":0.8,"contextWindow":32768,"supportsUsage":true},
                  "executionSettings":{"policyVersion":"agent-execution-policy-v1","decisionMaxOutputTokens":512,"finalMaxOutputTokens":2000,"decisionResponseFormat":"PROMPT_ONLY","thinkingMode":"PROVIDER_DEFAULT","modelCallTimeoutSeconds":30,"decisionProtocolMode":"NATIVE_TOOL_CALL","sources":{"decisionProtocolMode":"AGENT_OVERRIDE"}},
                  "retrieval":{"topK":5,"similarityThreshold":0.2,"useRerank":false,"knowledgeBases":[]},
                  "tools":[]
                }
                """);
        assertThat(snapshot.path("executionSettings").path("decisionProtocolMode").asText())
                .isEqualTo("NATIVE_TOOL_CALL");
        assertThat(snapshot.path("executionSettings").path("sources").path("decisionProtocolMode").asText())
                .isEqualTo("AGENT_OVERRIDE");
        assertThat(snapshot.has("conversationContext")).isFalse();
    }

    @Test
    void shouldProjectAllowlistedConversationContextWithoutLeakingUnknownFields() {
        JsonNode snapshot = traces.executionSnapshot("""
                {
                  "snapshotVersion":"agent-task-snapshot-v2",
                  "agent":{"agentId":"1","systemPrompt":"p","status":"ACTIVE","maxDecisionTurns":6,"maxToolCalls":4,"maxTotalTokens":8000,"timeoutSeconds":120},
                  "runtime":{"decisionProtocolVersion":"agent-decision-json-v1","promptRulesVersion":"agent-runtime-rules-v2","applicationRevision":"rev"},
                  "chatModel":{"profileCode":"openai-compatible-default","provider":"openai-compatible","model":"glm-5.2","temperature":0.2,"topP":0.8,"contextWindow":32768,"supportsUsage":true},
                  "retrieval":{"topK":5,"similarityThreshold":0.2,"useRerank":false,"knowledgeBases":[]},
                  "tools":[],
                  "conversationContext":{
                    "conversationId":9007199254740993,
                    "turnIndex":2,
                    "windowPolicyVersion":"conversation-window-v1",
                    "maxHistoryTurns":6,
                    "maxHistoryTokens":1500,
                    "omittedTurnCount":1,
                    "internalSecret":"private-leak",
                    "historyTurns":[{
                      "taskId":9007199254740994,
                      "turnIndex":1,
                      "userInput":"帮我分析支付失败原因",
                      "finalAnswer":"请提供订单号",
                      "rawObservation":"private-obs"
                    }]
                  }
                }
                """);
        JsonNode conversation = snapshot.path("conversationContext");
        assertThat(conversation.path("conversationId").textValue()).isEqualTo("9007199254740993");
        assertThat(conversation.path("turnIndex").intValue()).isEqualTo(2);
        assertThat(conversation.path("windowPolicyVersion").textValue()).isEqualTo("conversation-window-v1");
        assertThat(conversation.path("omittedTurnCount").intValue()).isEqualTo(1);
        assertThat(conversation.has("internalSecret")).isFalse();
        assertThat(conversation.path("historyTurns")).hasSize(1);
        assertThat(conversation.path("historyTurns").get(0).path("taskId").textValue()).isEqualTo("9007199254740994");
        assertThat(conversation.path("historyTurns").get(0).has("rawObservation")).isFalse();
        assertThat(snapshot.toString()).doesNotContain("private-leak", "private-obs");
    }

    private TaskTraceView.ToolCall toolCall(long id, long toolId, String toolCode) {
        OffsetDateTime now = OffsetDateTime.now();
        return new TaskTraceView.ToolCall(id, toolId, toolCode, toolCode,
                objectMapper.createObjectNode(), objectMapper.createObjectNode(),
                "SUCCESS", 0, 5, null, null, now, now, now);
    }

    private TaskTraceView.Step stepWithToolCalls(TaskTraceView.ToolCall... calls) {
        OffsetDateTime now = OffsetDateTime.now();
        return new TaskTraceView.Step(102L, 0, "TOOL_CALL", "SUCCESS", "Tool",
                objectMapper.createObjectNode(), null, null, now, now, 5L, now,
                List.of(), List.of(), List.of(calls));
    }

    private JsonNode projectRequest(ObjectNode request, String callType) {
        var call = new TaskTraceView.LlmCall(101L, callType, "openai-compatible", "model", "model",
                request, "answer", "stop", "provider-id", 5, 3, 8, "EXACT", 2,
                "SUCCESS", null, null, OffsetDateTime.now());
        var step = new TaskTraceView.Step(102L, 0, "LLM_DECISION", "SUCCESS", "Decision",
                objectMapper.createObjectNode(), null, null, OffsetDateTime.now(), OffsetDateTime.now(),
                2L, OffsetDateTime.now(), List.of(call), List.of(), List.of());
        return traces.steps(new TaskTraceView(91, "RUNNING", List.of(step)))
                .getFirst().llmCalls().getFirst().requestSnapshot();
    }
}
