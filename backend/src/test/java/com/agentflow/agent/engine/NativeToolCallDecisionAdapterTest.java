package com.agentflow.agent.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot;
import com.agentflow.infra.llm.LlmTokenUsage;
import com.agentflow.infra.llm.LlmToolCall;
import com.agentflow.infra.llm.LlmToolChatResult;
import com.agentflow.infra.llm.LlmToolDefinition;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.List;
import org.junit.jupiter.api.Test;

class NativeToolCallDecisionAdapterTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final NativeToolCallDecisionAdapter adapter = new NativeToolCallDecisionAdapter(mapper);

    @Test
    void shouldProjectBuiltinAndMcpSnapshotToolsWithoutInternalMetadata() {
        ObjectNode orderSchema = mapper.createObjectNode().put("type", "object");
        orderSchema.putObject("properties").putObject("orderNo").put("type", "string");
        ObjectNode mcpSchema = mapper.createObjectNode().put("type", "object");
        mcpSchema.putObject("properties").putObject("channelCode").put("type", "string");

        List<LlmToolDefinition> projected = adapter.projectTools(List.of(
                new AgentTaskExecutionSnapshot.ToolSnapshot(
                        "11", "order_query", "Order Query", "Lookup order status",
                        orderSchema, "hash-1", "builtin-v1", 2000, "BUILTIN", null, null),
                new AgentTaskExecutionSnapshot.ToolSnapshot(
                        "12", "mcp__demo_pay__payment_channel_status_query", "Channel Status",
                        "Query payment channel", mcpSchema, "hash-2", "mcp-v1", 3000, "MCP", "901", "demo_pay")
        ));

        assertThat(projected).hasSize(2);
        assertThat(projected.get(0).name()).isEqualTo("order_query");
        assertThat(projected.get(0).description()).isEqualTo("Lookup order status");
        assertThat(projected.get(0).inputSchema()).isEqualTo(orderSchema);
        assertThat(projected.get(1).name()).isEqualTo("mcp__demo_pay__payment_channel_status_query");
        assertThat(projected.get(1).description()).isEqualTo("Query payment channel");
        assertThat(projected.get(1).inputSchema()).isEqualTo(mcpSchema);
        assertThat(mapper.valueToTree(projected).toString())
                .doesNotContain("mcpServerId", "endpointUrl", "secretRef", "authHeaderName");
    }

    @Test
    void shouldNormalizeSingleValidNativeToolCallIntoToolCallDecisionAndSafeTrace() throws Exception {
        LlmToolChatResult response = new LlmToolChatResult(
                null,
                List.of(new LlmToolCall("call_1", "order_query", "{\"orderNo\":\"order_1024\"}")),
                "glm-5.2",
                "tool_calls",
                LlmTokenUsage.known(100, 20, 120),
                "req-1",
                12
        );

        AgentDecision decision = adapter.toDecision(response, allowedTools());

        assertThat(decision).isInstanceOf(ToolCallDecision.class);
        ToolCallDecision call = (ToolCallDecision) decision;
        assertThat(call.toolId()).isEqualTo(11L);
        assertThat(call.toolCode()).isEqualTo("order_query");
        assertThat(call.arguments().path("orderNo").asText()).isEqualTo("order_1024");

        JsonNode trace = mapper.readTree(adapter.safeTraceResponse(decision, response));
        assertThat(trace.path("type").asText()).isEqualTo("CALL_TOOL");
        assertThat(trace.path("decisionProtocolMode").asText()).isEqualTo("NATIVE_TOOL_CALL");
        assertThat(trace.path("toolCalls")).hasSize(1);
        assertThat(trace.path("toolCalls").get(0).path("id").asText()).isEqualTo("call_1");
        assertThat(trace.path("toolCalls").get(0).path("name").asText()).isEqualTo("order_query");
        assertThat(trace.path("toolCalls").get(0).path("arguments").path("orderNo").asText()).isEqualTo("order_1024");
    }

    @Test
    void shouldNormalizeTextOnlyStopIntoFinishAndStripHiddenThinking() throws Exception {
        LlmToolChatResult response = new LlmToolChatResult(
                "<think>hidden reasoning</think> All evidence collected; explain timeout cause.",
                List.of(),
                "glm-5.2",
                "stop",
                LlmTokenUsage.known(80, 15, 95),
                "req-2",
                9
        );

        AgentDecision decision = adapter.toDecision(response, allowedTools());

        assertThat(decision).isInstanceOf(FinalAnswerDecision.class);
        FinalAnswerDecision finish = (FinalAnswerDecision) decision;
        assertThat(finish.answerPlan()).isEqualTo("All evidence collected; explain timeout cause.");
        assertThat(finish.answerPlan()).doesNotContain("hidden reasoning");

        JsonNode trace = mapper.readTree(adapter.safeTraceResponse(decision, response));
        assertThat(trace.path("type").asText()).isEqualTo("FINISH");
        assertThat(trace.path("decisionProtocolMode").asText()).isEqualTo("NATIVE_TOOL_CALL");
        assertThat(trace.path("toolCalls")).isEmpty();
        assertThat(trace.toString()).doesNotContain("hidden reasoning");
    }

    @Test
    void shouldRejectParallelToolCallsUnboundToolAndInvalidArgumentsAsInvalidDecision() {
        List<LlmToolChatResult> invalidResponses = List.of(
                new LlmToolChatResult(
                        null,
                        List.of(
                                new LlmToolCall("call_1", "order_query", "{\"orderNo\":\"order_1024\"}"),
                                new LlmToolCall("call_2", "payment_log_query", "{\"orderNo\":\"order_1024\"}")
                        ),
                        "glm-5.2", "tool_calls", LlmTokenUsage.unknown(), null, 5
                ),
                new LlmToolChatResult(
                        null,
                        List.of(new LlmToolCall("call_1", "report_generate", "{\"orderNo\":\"order_1024\"}")),
                        "glm-5.2", "tool_calls", LlmTokenUsage.unknown(), null, 5
                ),
                new LlmToolChatResult(
                        null,
                        List.of(new LlmToolCall("call_1", "order_query", "[\"not-an-object\"]")),
                        "glm-5.2", "tool_calls", LlmTokenUsage.unknown(), null, 5
                ),
                new LlmToolChatResult(
                        null,
                        List.of(new LlmToolCall("call_1", "order_query", "{\"orderNo\":\"a\",\"orderNo\":\"b\"}")),
                        "glm-5.2", "tool_calls", LlmTokenUsage.unknown(), null, 5
                ),
                new LlmToolChatResult(
                        null,
                        List.of(new LlmToolCall("call_1", "order_query", "{bad json")),
                        "glm-5.2", "tool_calls", LlmTokenUsage.unknown(), null, 5
                ),
                new LlmToolChatResult(
                        null,
                        List.of(new LlmToolCall("call_1", "order_query", "{}{}")),
                        "glm-5.2", "tool_calls", LlmTokenUsage.unknown(), null, 5
                ),
                new LlmToolChatResult(
                        "claimed tool calls but returned none",
                        List.of(),
                        "glm-5.2", "tool_calls", LlmTokenUsage.unknown(), null, 5
                )
        );

        for (LlmToolChatResult invalid : invalidResponses) {
            assertThatThrownBy(() -> adapter.toDecision(invalid, allowedTools()))
                    .isInstanceOfSatisfying(AgentExecutionException.class, ex ->
                            assertThat(ex.failureType()).isEqualTo(AgentFailureType.INVALID_DECISION));
        }
    }

    private List<AgentToolSpec> allowedTools() {
        ObjectNode schema = mapper.createObjectNode().put("type", "object");
        return List.of(
                new AgentToolSpec(11L, "order_query", "Order Query", "Lookup order", schema),
                new AgentToolSpec(12L, "payment_log_query", "Payment Log", "Lookup logs", schema)
        );
    }
}
