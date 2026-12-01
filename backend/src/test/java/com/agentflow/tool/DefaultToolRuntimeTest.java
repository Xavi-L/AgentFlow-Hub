package com.agentflow.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.agentflow.agent.engine.TaskExecutionProperties;
import com.agentflow.agent.engine.TaskExternalCallDeadline;
import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.tool.adapter.mcp.McpToolExecutor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

class DefaultToolRuntimeTest {
    private final ObjectMapper objectMapper = new ObjectMapper();
    private ToolDefinitionService definitionService;
    private BuiltinToolExecutor executor;
    private ToolCallLogService logService;
    private DefaultToolRuntime runtime;
    private ToolDefinition definition;

    @BeforeEach
    void setUp() throws Exception {
        definitionService = Mockito.mock(ToolDefinitionService.class);
        executor = Mockito.mock(BuiltinToolExecutor.class);
        logService = Mockito.mock(ToolCallLogService.class);
        runtime = new DefaultToolRuntime(
                definitionService,
                new ToolArgumentValidator(),
                executor,
                logService,
                Clock.fixed(Instant.parse("2026-05-01T04:00:00Z"), ZoneOffset.UTC)
        );
        definition = definition();
    }

    @Test
    void shouldExecuteAndCompleteOneRunningLog() throws Exception {
        JsonNode arguments = objectMapper.readTree("{\"orderNo\":\"order_1024\"}");
        JsonNode data = objectMapper.readTree("{\"orderNo\":\"order_1024\"}");
        when(definitionService.findActiveById(definition.id())).thenReturn(Optional.of(definition));
        when(logService.recordRunning(any(), any(), any())).thenReturn(501L);
        when(executor.execute(definition, arguments)).thenReturn(
                new BuiltinToolHandler.HandlerResult("safe summary", data)
        );

        ToolExecutionResult result = runtime.execute(ToolExecutionCommand.standalone(definition.id(), arguments));

        assertThat(result.success()).isTrue();
        assertThat(result.toolCode()).isEqualTo("order_query");
        assertThat(result.summary()).isEqualTo("safe summary");
        assertThat(result.data()).isEqualTo(data);
        assertThat(result.errorCode()).isNull();
        assertThat(result.latencyMs()).isGreaterThanOrEqualTo(0);
        verify(logService).recordRunning(any(), any(), any());
        verify(logService).recordSuccess(501L, result);
        verify(logService, never()).recordFailed(any(), any());
    }

    @Test
    void shouldNotInvokeTheHandlerWhenTheRunningLogCannotBePersisted() throws Exception {
        JsonNode arguments = objectMapper.readTree("{\"orderNo\":\"order_1024\"}");
        when(definitionService.findActiveById(definition.id())).thenReturn(Optional.of(definition));
        when(logService.recordRunning(any(), any(), any()))
                .thenThrow(new IllegalStateException("running trace write failed"));

        assertThatThrownBy(() -> runtime.execute(ToolExecutionCommand.standalone(definition.id(), arguments))).isInstanceOf(IllegalStateException.class)
                .hasMessage("running trace write failed");

        verifyNoInteractions(executor);
        verify(logService, never()).recordSuccess(any(), any());
        verify(logService, never()).recordFailed(any(), any());
    }

    @Test
    void shouldRejectResolvedInvalidArgumentsWithoutCreatingARunningLog() throws Exception {
        JsonNode arguments = objectMapper.readTree("{\"orderNo\":\"   \",\"extra\":true}");
        ToolExecutionCommand command = ToolExecutionCommand.standalone(definition.id(), arguments);
        when(definitionService.findActiveById(definition.id())).thenReturn(Optional.of(definition));

        assertThatThrownBy(() -> runtime.execute(command))
                .isInstanceOfSatisfying(BusinessException.class, ex -> assertThat(ex.getErrorCode())
                        .isEqualTo(ErrorCode.TOOL_ARGUMENT_INVALID));

        ArgumentCaptor<ToolExecutionResult> resultCaptor = ArgumentCaptor.forClass(ToolExecutionResult.class);
        verify(logService).recordRejected(any(), any(), resultCaptor.capture(), any());
        assertThat(resultCaptor.getValue().errorCode()).isEqualTo("TOOL_ARGUMENT_INVALID");
        assertThat(resultCaptor.getValue().errorMessage()).isEqualTo("Tool arguments are invalid");
        verify(logService, never()).recordRunning(any(), any(), any());
        verifyNoInteractions(executor);
    }

    @Test
    void shouldRejectPaymentLimitOnlyBeforeCreatingARunningLog() throws Exception {
        ToolDefinition paymentDefinition = paymentDefinition();
        JsonNode arguments = objectMapper.readTree("{\"limit\":10}");
        ToolExecutionCommand command = ToolExecutionCommand.standalone(paymentDefinition.id(), arguments);
        when(definitionService.findActiveById(paymentDefinition.id()))
                .thenReturn(Optional.of(paymentDefinition));

        assertThatThrownBy(() -> runtime.execute(command))
                .isInstanceOfSatisfying(BusinessException.class, ex -> assertThat(ex.getErrorCode())
                        .isEqualTo(ErrorCode.TOOL_ARGUMENT_INVALID));

        ArgumentCaptor<ToolExecutionResult> resultCaptor = ArgumentCaptor.forClass(ToolExecutionResult.class);
        verify(logService).recordRejected(any(), any(), resultCaptor.capture(), any());
        assertThat(resultCaptor.getValue().toolCode()).isEqualTo("payment_log_query");
        assertThat(resultCaptor.getValue().errorCode()).isEqualTo("TOOL_ARGUMENT_INVALID");
        verify(logService, never()).recordRunning(any(), any(), any());
        verifyNoInteractions(executor);
    }

    @Test
    void shouldExecuteReportThroughTheSharedRuntimeAndCompleteOneRunningLog() throws Exception {
        ToolDefinition reportDefinition = reportDefinition();
        JsonNode arguments = objectMapper.readTree("""
                {
                  "title":"order_1024 支付失败分析报告",
                  "summary":"订单支付失败。",
                  "suggestions":["检查网关状态。"]
                }
                """);
        JsonNode data = objectMapper.createObjectNode().put(
                "markdown",
                "# order_1024 支付失败分析报告\n\n## 结论\n订单支付失败。"
        );
        when(definitionService.findActiveById(reportDefinition.id()))
                .thenReturn(Optional.of(reportDefinition));
        when(logService.recordRunning(any(), any(), any())).thenReturn(505L);
        when(executor.execute(reportDefinition, arguments)).thenReturn(
                new BuiltinToolHandler.HandlerResult("已生成 Markdown 处理报告。", data)
        );

        ToolExecutionResult result = runtime.execute(
                ToolExecutionCommand.standalone(reportDefinition.id(), arguments)
        );

        assertThat(result.success()).isTrue();
        assertThat(result.toolCode()).isEqualTo("report_generate");
        assertThat(result.summary()).isEqualTo("已生成 Markdown 处理报告。");
        assertThat(result.data()).isEqualTo(data);
        verify(logService).recordRunning(any(), any(), any());
        verify(logService).recordSuccess(505L, result);
        verify(logService, never()).recordFailed(any(), any());
    }

    @Test
    void shouldRejectInvalidReportArrayBeforeCreatingARunningLog() throws Exception {
        ToolDefinition reportDefinition = reportDefinition();
        JsonNode arguments = objectMapper.readTree("""
                {"title":"报告","summary":"结论","suggestions":["有效建议",29]}
                """);
        ToolExecutionCommand command = ToolExecutionCommand.standalone(reportDefinition.id(), arguments);
        when(definitionService.findActiveById(reportDefinition.id()))
                .thenReturn(Optional.of(reportDefinition));

        assertThatThrownBy(() -> runtime.execute(command))
                .isInstanceOfSatisfying(BusinessException.class, ex -> assertThat(ex.getErrorCode())
                        .isEqualTo(ErrorCode.TOOL_ARGUMENT_INVALID));

        ArgumentCaptor<ToolExecutionResult> resultCaptor = ArgumentCaptor.forClass(ToolExecutionResult.class);
        verify(logService).recordRejected(any(), any(), resultCaptor.capture(), any());
        assertThat(resultCaptor.getValue().toolCode()).isEqualTo("report_generate");
        assertThat(resultCaptor.getValue().errorCode()).isEqualTo("TOOL_ARGUMENT_INVALID");
        verify(logService, never()).recordRunning(any(), any(), any());
        verifyNoInteractions(executor);
    }

    @Test
    void shouldRejectActiveMcpDefinitionOnStandaloneExecutionWithoutCallingExecutors() throws Exception {
        ToolDefinition mcpDefinition = mcpDefinition();
        ToolExecutorRouter router = Mockito.mock(ToolExecutorRouter.class);
        McpToolExecutor mcpToolExecutor = Mockito.mock(McpToolExecutor.class);
        DefaultToolRuntime mcpRuntime = new DefaultToolRuntime(
                definitionService,
                new ToolArgumentValidator(),
                router,
                mcpToolExecutor,
                logService,
                Clock.fixed(Instant.parse("2026-05-01T04:00:00Z"), ZoneOffset.UTC),
                new TaskExternalCallDeadline(new TaskExecutionProperties())
        );
        when(definitionService.findActiveById(mcpDefinition.id())).thenReturn(Optional.of(mcpDefinition));

        assertThatThrownBy(() -> mcpRuntime.execute(
                ToolExecutionCommand.standalone(mcpDefinition.id(), objectMapper.createObjectNode())
        )).isInstanceOfSatisfying(BusinessException.class, ex ->
                assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.COMMON_PARAM_INVALID));

        ArgumentCaptor<ToolExecutionResult> resultCaptor = ArgumentCaptor.forClass(ToolExecutionResult.class);
        verify(logService).recordRejected(any(), any(), resultCaptor.capture(), any());
        assertThat(resultCaptor.getValue().toolCode()).isEqualTo("mcp__demo__payment_channel_status_query");
        assertThat(resultCaptor.getValue().errorCode()).isEqualTo("COMMON_PARAM_INVALID");
        verify(logService, never()).recordRunning(any(), any(), any());
        verifyNoInteractions(router, mcpToolExecutor);
    }

    @Test
    void shouldReturnToolNotFoundWithoutWritingALog() {
        when(definitionService.findActiveById(999L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> runtime.execute(ToolExecutionCommand.standalone(
                999L,
                objectMapper.createObjectNode()
        ))).isInstanceOfSatisfying(BusinessException.class, ex -> assertThat(ex.getErrorCode())
                .isEqualTo(ErrorCode.TOOL_NOT_FOUND));

        verifyNoInteractions(logService, executor);
    }

    @Test
    void shouldPersistCommonNotFoundAsFailedAndPreserveTheHttpFacingError() throws Exception {
        JsonNode arguments = objectMapper.readTree("{\"orderNo\":\"order_missing\"}");
        when(definitionService.findActiveById(definition.id())).thenReturn(Optional.of(definition));
        when(logService.recordRunning(any(), any(), any())).thenReturn(502L);
        when(executor.execute(definition, arguments))
                .thenThrow(new BusinessException(ErrorCode.COMMON_NOT_FOUND));

        assertThatThrownBy(() -> runtime.execute(ToolExecutionCommand.standalone(definition.id(), arguments)))
                .isInstanceOfSatisfying(BusinessException.class, ex -> assertThat(ex.getErrorCode())
                        .isEqualTo(ErrorCode.COMMON_NOT_FOUND));

        ArgumentCaptor<ToolExecutionResult> resultCaptor = ArgumentCaptor.forClass(ToolExecutionResult.class);
        verify(logService).recordFailed(org.mockito.ArgumentMatchers.eq(502L), resultCaptor.capture());
        assertThat(resultCaptor.getValue().errorCode()).isEqualTo("COMMON_NOT_FOUND");
        assertThat(resultCaptor.getValue().errorMessage()).isEqualTo("Resource not found");
    }

    @Test
    void shouldHideUnknownExecutorDetailsBehindTheStableToolFailure() throws Exception {
        JsonNode arguments = objectMapper.readTree("{\"orderNo\":\"order_1024\"}");
        when(definitionService.findActiveById(definition.id())).thenReturn(Optional.of(definition));
        when(logService.recordRunning(any(), any(), any())).thenReturn(503L);
        when(executor.execute(definition, arguments))
                .thenThrow(new IllegalStateException("database password must not leak"));

        assertThatThrownBy(() -> runtime.execute(ToolExecutionCommand.standalone(definition.id(), arguments)))
                .isInstanceOfSatisfying(BusinessException.class, ex -> {
                    assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.TOOL_EXECUTION_FAILED);
                    assertThat(ex.getMessage()).doesNotContain("password");
                });

        ArgumentCaptor<ToolExecutionResult> resultCaptor = ArgumentCaptor.forClass(ToolExecutionResult.class);
        verify(logService).recordFailed(org.mockito.ArgumentMatchers.eq(503L), resultCaptor.capture());
        assertThat(resultCaptor.getValue().errorCode()).isEqualTo("TOOL_EXECUTION_FAILED");
        assertThat(resultCaptor.getValue().errorMessage()).isEqualTo("Tool execution failed");
        assertThat(resultCaptor.getValue().errorMessage()).doesNotContain("password");
    }

    @Test
    void shouldNotMisclassifySuccessLogFinalizationFailureAsAHandlerFailure() throws Exception {
        JsonNode arguments = objectMapper.readTree("{\"orderNo\":\"order_1024\"}");
        JsonNode data = objectMapper.readTree("{\"orderNo\":\"order_1024\"}");
        when(definitionService.findActiveById(definition.id())).thenReturn(Optional.of(definition));
        when(logService.recordRunning(any(), any(), any())).thenReturn(504L);
        when(executor.execute(definition, arguments)).thenReturn(
                new BuiltinToolHandler.HandlerResult("safe summary", data)
        );
        doThrow(new IllegalStateException("terminal log update failed"))
                .when(logService).recordSuccess(org.mockito.ArgumentMatchers.eq(504L), any());

        assertThatThrownBy(() -> runtime.execute(ToolExecutionCommand.standalone(definition.id(), arguments)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("terminal log update failed");

        verify(logService, never()).recordFailed(any(), any());
    }

    private ToolDefinition definition() throws Exception {
        return new ToolDefinition(
                270000000000000001L,
                "order_query",
                "Order Query",
                "description",
                "BUILTIN",
                objectMapper.readTree("""
                        {
                          "type": "object",
                          "properties": {
                            "orderNo": {"type": "string", "minLength": 1, "maxLength": 64}
                          },
                          "required": ["orderNo"],
                          "additionalProperties": false
                        }
                        """),
                objectMapper.createObjectNode(),
                objectMapper.readTree("{\"handler\":\"orderQueryTool\",\"readonly\":true}"),
                3000,
                0,
                false,
                "MEDIUM",
                "ACTIVE"
        );
    }

    private ToolDefinition paymentDefinition() throws Exception {
        return new ToolDefinition(
                280000000000000001L,
                "payment_log_query",
                "Payment Log Query",
                "description",
                "BUILTIN",
                objectMapper.readTree("""
                        {
                          "type": "object",
                          "properties": {
                            "orderNo": {"type": "string", "minLength": 1, "maxLength": 64},
                            "errorCode": {"type": "string", "minLength": 1, "maxLength": 64},
                            "limit": {"type": "integer", "minimum": 1, "maximum": 20, "default": 10}
                          },
                          "anyOf": [
                            {"required": ["orderNo"]},
                            {"required": ["errorCode"]}
                          ],
                          "additionalProperties": false
                        }
                        """),
                objectMapper.createObjectNode(),
                objectMapper.readTree("{\"handler\":\"paymentLogQueryTool\",\"readonly\":true}"),
                5000,
                0,
                false,
                "MEDIUM",
                "ACTIVE"
        );
    }

    private ToolDefinition mcpDefinition() throws Exception {
        return new ToolDefinition(
                300000000000000001L,
                "mcp__demo__payment_channel_status_query",
                "Payment channel status",
                "description",
                "MCP",
                objectMapper.readTree("""
                        {
                          "type": "object",
                          "properties": {
                            "channel": {"type": "string", "minLength": 1, "maxLength": 64}
                          },
                          "required": ["channel"],
                          "additionalProperties": false
                        }
                        """),
                objectMapper.createObjectNode(),
                objectMapper.readTree("{\"readonly\":true,\"remoteToolName\":\"payment_channel_status_query\"}"),
                3000,
                0,
                false,
                "MEDIUM",
                "ACTIVE",
                901L,
                "demo",
                "Demo MCP"
        );
    }

    private ToolDefinition reportDefinition() throws Exception {
        return new ToolDefinition(
                290000000000000001L,
                "report_generate",
                "Report Generate",
                "description",
                "BUILTIN",
                objectMapper.readTree("""
                        {
                          "type":"object",
                          "properties":{
                            "title":{"type":"string","minLength":1,"maxLength":255},
                            "summary":{"type":"string","minLength":1,"maxLength":4000},
                            "rootCause":{"type":"string","minLength":1,"maxLength":4000},
                            "suggestions":{
                              "type":"array",
                              "minItems":1,
                              "maxItems":20,
                              "items":{"type":"string","minLength":1,"maxLength":1000}
                            }
                          },
                          "required":["title","summary"],
                          "additionalProperties":false
                        }
                        """),
                objectMapper.createObjectNode(),
                objectMapper.readTree("{\"handler\":\"reportGenerateTool\",\"readonly\":true}"),
                10000,
                0,
                false,
                "LOW",
                "ACTIVE"
        );
    }
}
