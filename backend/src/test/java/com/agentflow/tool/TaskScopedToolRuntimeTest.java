package com.agentflow.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.agentflow.agent.configversion.ConfigCanonicalJson;
import com.agentflow.agent.engine.TaskExecutionProperties;
import com.agentflow.agent.engine.TaskExternalCallDeadline;
import com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot;
import com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot.AgentSnapshot;
import com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot.ChatModelSnapshot;
import com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot.RetrievalSnapshot;
import com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot.RuntimeSnapshot;
import com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot.ToolSnapshot;
import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.mcp.model.McpServer;
import com.agentflow.tool.adapter.mcp.McpToolExecutor;
import com.agentflow.tool.adapter.mcp.McpToolExecutor.McpExecutionTarget;
import com.agentflow.tool.policy.ToolApprovalRequiredException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

class TaskScopedToolRuntimeTest {
    private static final Instant NOW = Instant.parse("2026-09-01T00:00:00Z");
    private static final long MCP_TOOL_ID = 12L;
    private static final String MCP_TOOL_CODE = "mcp__demo__payment_channel_status_query";
    private final ObjectMapper mapper = new ObjectMapper();
    private ToolDefinitionService definitions;
    private BuiltinToolExecutor executor;
    private ToolCallLogService logs;
    private DefaultToolRuntime runtime;
    private McpToolExecutor mcp;
    private TaskExternalCallDeadline externalCalls;
    private DefaultToolRuntime mcpRuntime;
    private ToolDefinition current;
    private JsonNode arguments;

    @BeforeEach
    void setUp() throws Exception {
        definitions = Mockito.mock(ToolDefinitionService.class);
        executor = Mockito.mock(BuiltinToolExecutor.class);
        logs = Mockito.mock(ToolCallLogService.class);
        mcp = Mockito.mock(McpToolExecutor.class);
        externalCalls = new TaskExternalCallDeadline(new TaskExecutionProperties());
        runtime = new DefaultToolRuntime(definitions, new ToolArgumentValidator(), executor, logs,
                Clock.fixed(NOW, ZoneOffset.UTC));
        mcpRuntime = new DefaultToolRuntime(definitions, new ToolArgumentValidator(),
                new ToolExecutorRouter(executor, mcp), mcp, logs, Clock.fixed(NOW, ZoneOffset.UTC),
                externalCalls);
        current = definition(mapper.readTree("""
                {"type":"object","properties":{"orderNo":{"type":"string","minLength":1}},
                 "required":["orderNo"],"additionalProperties":false}
                """), "builtin-v1", 3_000);
        arguments = mapper.readTree("{\"orderNo\":\"order_1024\"}");
        when(definitions.findActiveById(11L)).thenReturn(Optional.of(current));
        when(logs.recordRunning(any(), any(), any())).thenReturn(100L);
    }

    @Test
    void shouldUseFrozenMetadataAndTimeoutWithoutReadingBindingsAndLogBeforeReturning() {
        ToolSnapshot frozen = frozen(current.inputSchema(), "builtin-v1", 400);
        var worker = new java.util.concurrent.atomic.AtomicReference<Thread>();
        when(executor.execute(any(), any())).thenAnswer(invocation -> {
            worker.set(Thread.currentThread());
            assertThat(worker.get().getName()).isEqualTo("agent-tool-21");
            return new BuiltinToolHandler.HandlerResult("safe result", mapper.createObjectNode().put("found", true));
        });

        ToolExecutionCommand command = command(frozen, NOW.plusSeconds(5), () -> { });
        ((com.fasterxml.jackson.databind.node.ObjectNode) arguments).put("orderNo", "mutated");
        ToolExecutionResult result = runtime.execute(command);
        assertThat(worker.get().getName()).isEqualTo("agent-task-external-call");

        ArgumentCaptor<ToolDefinition> executed = ArgumentCaptor.forClass(ToolDefinition.class);
        ArgumentCaptor<JsonNode> supplied = ArgumentCaptor.forClass(JsonNode.class);
        verify(executor).execute(executed.capture(), supplied.capture());
        assertThat(executed.getValue().name()).isEqualTo("Frozen tool name");
        assertThat(executed.getValue().timeoutMs()).isEqualTo(400);
        assertThat(supplied.getValue().path("orderNo").asText()).isEqualTo("order_1024");
        assertThat(result.success()).isTrue();
        var order = Mockito.inOrder(logs, executor);
        order.verify(logs).recordRunning(any(), eq(command), any());
        order.verify(executor).execute(any(), any());
        order.verify(logs).recordSuccess(100L, result);
        verify(definitions, never()).listActive();
    }

    @Test
    void shouldRevalidateCachedObservationWithoutAnActualCallOrCallLog() {
        ToolExecutionCommand command = command(frozen(current.inputSchema(), "builtin-v1", 500),
                NOW.plusSeconds(5), () -> { });
        runtime.validateTaskSnapshot(command);
        verifyNoInteractions(executor, logs);

        when(definitions.findActiveById(11L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> runtime.validateTaskSnapshot(command))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.TOOL_NOT_FOUND));
        verifyNoInteractions(executor, logs);
    }

    @Test
    void shouldRejectDisabledOrDeletedToolDespiteItsPresenceInSnapshot() {
        when(definitions.findActiveById(11L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> runtime.execute(command(frozen(current.inputSchema(), "builtin-v1", 500),
                NOW.plusSeconds(5), () -> { })))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.TOOL_NOT_FOUND));

        verify(logs).recordRejected(any(), any(), any(), any());
        verify(logs, never()).recordRunning(any(), any(), any());
        verifyNoInteractions(executor);
    }

    @Test
    void shouldRejectSchemaOrImplementationDriftBeforeTheHandler() throws Exception {
        JsonNode changedSchema = mapper.readTree("{\"type\":\"object\",\"properties\":{}}");
        assertSnapshotRejected(frozen(changedSchema, "builtin-v1", 500));
        assertSnapshotRejected(frozen(current.inputSchema(), "builtin-v2", 500));
        when(definitions.findActiveById(11L)).thenReturn(Optional.of(
                definition(current.inputSchema(), "builtin-v2", 3_000)));
        assertSnapshotRejected(frozen(current.inputSchema(), "builtin-v1", 500));
        verifyNoInteractions(executor);
    }

    @Test
    void shouldRejectForgedHashAndMissingAllowlistEntry() {
        ToolSnapshot forged = new ToolSnapshot("11", "order_query", "name", "description",
                current.inputSchema(), "forged", "builtin-v1", 500);
        assertSnapshotRejected(forged);
        AgentTaskExecutionSnapshot empty = snapshot(List.of());
        assertThatThrownBy(() -> runtime.execute(ToolExecutionCommand.taskScoped(
                11L, 21L, 31L, 1L, 2L, empty, arguments, NOW.plusSeconds(5), () -> { })))
                .isInstanceOf(ToolTaskExecutionException.class);
        verifyNoInteractions(executor);
    }

    @Test
    void shouldRejectMissingTaskSnapshotInsteadOfFallingBackToCurrentRegistry() {
        assertThatThrownBy(() -> runtime.execute(ToolExecutionCommand.taskScoped(11L, 21L, 31L, arguments)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("complete task snapshot");
        verifyNoInteractions(definitions, executor, logs);
    }

    @Test
    void shouldRejectExpiredDeadlineBeforeCallingHandler() {
        assertThatThrownBy(() -> runtime.execute(command(frozen(current.inputSchema(), "builtin-v1", 500),
                NOW, () -> { })))
                .isInstanceOfSatisfying(ToolTaskExecutionException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo("TOOL_TIMEOUT"));
        verify(logs).recordRejected(any(), any(), any(), any());
        verifyNoInteractions(executor);
    }

    @Test
    void ordinaryThreadInterruptionDoesNotInventPersistentUserCancellation() {
        Thread.currentThread().interrupt();
        try {
            assertThatThrownBy(() -> runtime.execute(command(frozen(current.inputSchema(), "builtin-v1", 500),
                    NOW.plusSeconds(5), () -> { })))
                    .isInstanceOfSatisfying(ToolTaskExecutionException.class,
                            failure -> assertThat(failure.errorCode()).isEqualTo("AGENT_EXECUTION_INTERRUPTED"));
            verifyNoInteractions(executor);
            verify(logs).recordFailed(eq(100L), any());
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void shouldPreserveCancellationRaisedAfterHandlerAndFinishLogFirst() {
        AtomicBoolean cancelled = new AtomicBoolean();
        IllegalStateException cancellation = new IllegalStateException("cancelled");
        when(executor.execute(any(), any())).thenAnswer(invocation -> {
            cancelled.set(true);
            return new BuiltinToolHandler.HandlerResult("result", mapper.createObjectNode());
        });
        Runnable boundary = () -> {
            if (cancelled.get()) {
                throw cancellation;
            }
        };
        assertThatThrownBy(() -> runtime.execute(command(frozen(current.inputSchema(), "builtin-v1", 500),
                NOW.plusSeconds(5), boundary))).isSameAs(cancellation);
        ArgumentCaptor<ToolExecutionResult> failure = ArgumentCaptor.forClass(ToolExecutionResult.class);
        verify(logs).recordFailed(eq(100L), failure.capture());
        assertThat(failure.getValue().errorCode()).isEqualTo("TASK_BOUNDARY_ABORTED");
        verify(logs, never()).recordSuccess(any(), any());
    }

    @Test
    void shouldObserveCancellationWhileTheHandlerIsBlocked() throws Exception {
        AtomicBoolean cancelled = new AtomicBoolean();
        CountDownLatch interrupted = new CountDownLatch(1);
        IllegalStateException cancellation = new IllegalStateException("cancelled during call");
        when(executor.execute(any(), any())).thenAnswer(invocation -> {
            cancelled.set(true);
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException ex) {
                interrupted.countDown();
                Thread.currentThread().interrupt();
            }
            return new BuiltinToolHandler.HandlerResult("late", mapper.createObjectNode());
        });
        assertThatThrownBy(() -> runtime.execute(command(frozen(current.inputSchema(), "builtin-v1", 5_000),
                NOW.plusSeconds(5), () -> {
                    if (cancelled.get()) {
                        throw cancellation;
                    }
                }))).isSameAs(cancellation);
        assertThat(interrupted.await(1, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        verify(logs).recordFailed(eq(100L), any());
        verify(logs, never()).recordSuccess(any(), any());
    }

    @Test
    void shouldBoundBlockedHandlerByCurrentEmergencyTimeoutCapAndInterruptIt() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        when(definitions.findActiveById(11L)).thenReturn(Optional.of(
                definition(current.inputSchema(), "builtin-v1", 150)));
        when(executor.execute(any(), any())).thenAnswer(invocation -> {
            entered.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException ex) {
                interrupted.countDown();
                Thread.currentThread().interrupt();
            }
            return new BuiltinToolHandler.HandlerResult("late", mapper.createObjectNode());
        });
        long started = System.nanoTime();
        assertThatThrownBy(() -> runtime.execute(command(frozen(current.inputSchema(), "builtin-v1", 5_000),
                NOW.plusSeconds(5), () -> { })))
                .isInstanceOfSatisfying(ToolTaskExecutionException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo("TOOL_TIMEOUT"));
        assertThat(java.time.Duration.ofNanos(System.nanoTime() - started)).isLessThan(java.time.Duration.ofSeconds(2));
        assertThat(entered.getCount()).isZero();
        assertThat(interrupted.await(1, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        verify(logs).recordFailed(eq(100L), any());
        verify(logs, never()).recordSuccess(any(), any());
    }

    @Test
    void shouldExecuteMcpTaskToolWithCombinedTimeoutAndOrderedLifecycle() throws Exception {
        JsonNode schema = mcpSchema();
        ToolDefinition currentMcp = mcpDefinition(schema, "mcp-v1", 3_000);
        when(definitions.findActiveById(MCP_TOOL_ID)).thenReturn(Optional.of(currentMcp));
        McpExecutionTarget target = new McpExecutionTarget(
                server(4_000), "payment_channel_status_query", 3_000);
        when(mcp.validateAndResolveTarget(any(), any())).thenReturn(target);
        JsonNode data = mapper.createObjectNode().put("channel", "ALIPAY").put("status", "UP");
        when(mcp.execute(any(), eq(target), any(), anyInt(), any()))
                .thenReturn(new BuiltinToolHandler.HandlerResult("payment channel is UP", data));
        ToolSnapshot frozen = mcpFrozen(schema, 5_000);
        JsonNode args = mapper.readTree("{\"channel\":\"ALIPAY\"}");
        ToolExecutionCommand command = mcpCommand(frozen, args, NOW.plusSeconds(2), () -> { });

        ToolExecutionResult result = mcpRuntime.execute(command);

        assertThat(result.success()).isTrue();
        assertThat(result.toolCode()).isEqualTo(MCP_TOOL_CODE);
        ArgumentCaptor<ToolDefinition> executed = ArgumentCaptor.forClass(ToolDefinition.class);
        ArgumentCaptor<Integer> timeout = ArgumentCaptor.forClass(Integer.class);
        verify(mcp).execute(executed.capture(), eq(target), eq(args), timeout.capture(), any());
        // min(frozen 5000ms, current 3000ms, server 4000ms, remaining task deadline 2000ms)
        assertThat(timeout.getValue()).isEqualTo(2_000);
        assertThat(executed.getValue().type()).isEqualTo("MCP");
        assertThat(executed.getValue().mcpServerId()).isEqualTo(901L);
        assertThat(executed.getValue().mcpServerCode()).isEqualTo("demo");
        var order = Mockito.inOrder(logs, mcp);
        order.verify(logs).recordRunning(any(), eq(command), any());
        order.verify(mcp).execute(any(), any(), any(), anyInt(), any());
        order.verify(logs).recordSuccess(eq(100L), any());
        verify(logs, never()).recordFailed(any(), any());
        assertThat(externalCalls.availablePermits()).isEqualTo(externalCalls.capacity());
    }

    @Test
    void shouldRejectDeletedMcpToolWithoutExecutingOrRunning() throws Exception {
        when(definitions.findActiveById(MCP_TOOL_ID)).thenReturn(Optional.empty());
        ToolSnapshot frozen = mcpFrozen(mcpSchema(), 5_000);

        assertThatThrownBy(() -> mcpRuntime.execute(mcpCommand(frozen, NOW.plusSeconds(5), () -> { })))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.TOOL_NOT_FOUND));

        ArgumentCaptor<ToolExecutionResult> rejected = ArgumentCaptor.forClass(ToolExecutionResult.class);
        verify(logs).recordRejected(any(), any(), rejected.capture(), any());
        assertThat(rejected.getValue().errorCode()).isEqualTo("TOOL_NOT_FOUND");
        verify(logs, never()).recordRunning(any(), any(), any());
        verify(mcp, never()).execute(any(), any(), any(), anyInt(), any());
    }

    @Test
    void shouldRejectDisabledMcpServerBeforeExecution() throws Exception {
        when(definitions.findActiveById(MCP_TOOL_ID))
                .thenReturn(Optional.of(mcpDefinition(mcpSchema(), "mcp-v1", 3_000)));
        when(mcp.validateAndResolveTarget(any(), any()))
                .thenThrow(new BusinessException(ErrorCode.MCP_SERVER_DISABLED));

        assertThatThrownBy(() -> mcpRuntime.execute(
                mcpCommand(mcpFrozen(mcpSchema(), 5_000), NOW.plusSeconds(5), () -> { })))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.MCP_SERVER_DISABLED));

        ArgumentCaptor<ToolExecutionResult> rejected = ArgumentCaptor.forClass(ToolExecutionResult.class);
        verify(logs).recordRejected(any(), any(), rejected.capture(), any());
        assertThat(rejected.getValue().errorCode()).isEqualTo("MCP_SERVER_DISABLED");
        verify(logs, never()).recordRunning(any(), any(), any());
        verify(mcp, never()).execute(any(), any(), any(), anyInt(), any());
    }

    @Test
    void shouldRejectRuntimeSchemaTamperBeforeExecution() throws Exception {
        when(definitions.findActiveById(MCP_TOOL_ID))
                .thenReturn(Optional.of(mcpDefinition(mcpSchema(), "mcp-v1", 3_000)));
        when(mcp.validateAndResolveTarget(any(), any()))
                .thenThrow(new BusinessException(ErrorCode.TOOL_DEFINITION_CHANGED));

        assertThatThrownBy(() -> mcpRuntime.execute(
                mcpCommand(mcpFrozen(mcpSchema(), 5_000), NOW.plusSeconds(5), () -> { })))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.TOOL_DEFINITION_CHANGED));

        ArgumentCaptor<ToolExecutionResult> rejected = ArgumentCaptor.forClass(ToolExecutionResult.class);
        verify(logs).recordRejected(any(), any(), rejected.capture(), any());
        assertThat(rejected.getValue().errorCode()).isEqualTo("TOOL_DEFINITION_CHANGED");
        verify(logs, never()).recordRunning(any(), any(), any());
        verify(mcp, never()).execute(any(), any(), any(), anyInt(), any());
    }

    @Test
    void shouldRevalidateMcpTargetWhenCachedObservationIsReused() throws Exception {
        ToolExecutionCommand command = mcpCommand(
                mcpFrozen(mcpSchema(), 5_000), NOW.plusSeconds(5), () -> { });
        when(definitions.findActiveById(MCP_TOOL_ID))
                .thenReturn(Optional.of(mcpDefinition(mcpSchema(), "mcp-v1", 3_000)));
        when(mcp.validateAndResolveTarget(any(), any()))
                .thenThrow(new BusinessException(ErrorCode.MCP_SERVER_DISABLED));

        assertThatThrownBy(() -> mcpRuntime.validateTaskSnapshot(command))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.MCP_SERVER_DISABLED));
        verify(mcp).validateAndResolveTarget(any(), any());
        verify(mcp, never()).execute(any(), any(), any(), anyInt(), any());
        verifyNoInteractions(logs, executor);

        when(definitions.findActiveById(MCP_TOOL_ID)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> mcpRuntime.validateTaskSnapshot(command))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.TOOL_NOT_FOUND));
        verifyNoInteractions(logs, executor);
    }

    @Test
    void shouldRejectMcpArgumentsAgainstFrozenSchemaBeforeExecution() throws Exception {
        JsonNode schema = mcpSchema();
        when(definitions.findActiveById(MCP_TOOL_ID))
                .thenReturn(Optional.of(mcpDefinition(schema, "mcp-v1", 3_000)));
        when(mcp.validateAndResolveTarget(any(), any())).thenReturn(new McpExecutionTarget(
                server(4_000), "payment_channel_status_query", 3_000));
        JsonNode invalid = mapper.createObjectNode().put("channel", "");

        assertThatThrownBy(() -> mcpRuntime.execute(
                mcpCommand(mcpFrozen(schema, 5_000), invalid, NOW.plusSeconds(5), () -> { })))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getErrorCode()).isEqualTo(ErrorCode.TOOL_ARGUMENT_INVALID));

        ArgumentCaptor<ToolExecutionResult> rejected = ArgumentCaptor.forClass(ToolExecutionResult.class);
        verify(logs).recordRejected(any(), any(), rejected.capture(), any());
        assertThat(rejected.getValue().errorCode()).isEqualTo("TOOL_ARGUMENT_INVALID");
        verify(logs, never()).recordRunning(any(), any(), any());
        verify(mcp, never()).execute(any(), any(), any(), anyInt(), any());
    }

    @Test
    void shouldTimeOutSlowMcpExecutionAndReleasePermitOnlyAfterWorkerExits() throws Exception {
        JsonNode schema = mcpSchema();
        when(definitions.findActiveById(MCP_TOOL_ID))
                .thenReturn(Optional.of(mcpDefinition(schema, "mcp-v1", 150)));
        when(mcp.validateAndResolveTarget(any(), any())).thenReturn(new McpExecutionTarget(
                server(4_000), "payment_channel_status_query", 150));
        CountDownLatch interrupted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch workerExited = new CountDownLatch(1);
        when(mcp.execute(any(), any(), any(), anyInt(), any())).thenAnswer(invocation -> {
            try {
                while (true) {
                    try {
                        release.await();
                        break;
                    } catch (InterruptedException ex) {
                        interrupted.countDown();
                    }
                }
                return new BuiltinToolHandler.HandlerResult("late", mapper.createObjectNode());
            } finally {
                workerExited.countDown();
            }
        });
        ToolExecutionCommand command = mcpCommand(
                mcpFrozen(schema, 5_000), mapper.readTree("{\"channel\":\"ALIPAY\"}"),
                NOW.plusSeconds(5), () -> { });

        long started = System.nanoTime();
        assertThatThrownBy(() -> mcpRuntime.execute(command))
                .isInstanceOfSatisfying(ToolTaskExecutionException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo("TOOL_TIMEOUT"));
        assertThat(java.time.Duration.ofNanos(System.nanoTime() - started))
                .isLessThan(java.time.Duration.ofSeconds(2));
        assertThat(interrupted.await(1, TimeUnit.SECONDS)).isTrue();
        assertThat(externalCalls.availablePermits()).isLessThan(externalCalls.capacity());
        ArgumentCaptor<ToolExecutionResult> failed = ArgumentCaptor.forClass(ToolExecutionResult.class);
        verify(logs).recordFailed(eq(100L), failed.capture());
        assertThat(failed.getValue().errorCode()).isEqualTo("TOOL_TIMEOUT");
        verify(logs, never()).recordSuccess(any(), any());

        release.countDown();
        assertThat(workerExited.await(1, TimeUnit.SECONDS)).isTrue();
        awaitPermitsRestored();
        assertThat(externalCalls.availablePermits()).isEqualTo(externalCalls.capacity());
    }

    @Test
    void shouldCancelBlockedMcpExecutionAndReleasePermitOnlyAfterWorkerExits() throws Exception {
        JsonNode schema = mcpSchema();
        when(definitions.findActiveById(MCP_TOOL_ID))
                .thenReturn(Optional.of(mcpDefinition(schema, "mcp-v1", 5_000)));
        when(mcp.validateAndResolveTarget(any(), any())).thenReturn(new McpExecutionTarget(
                server(4_000), "payment_channel_status_query", 5_000));
        AtomicBoolean cancelled = new AtomicBoolean();
        IllegalStateException cancellation = new IllegalStateException("cancelled during MCP call");
        CountDownLatch interrupted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch workerExited = new CountDownLatch(1);
        when(mcp.execute(any(), any(), any(), anyInt(), any())).thenAnswer(invocation -> {
            cancelled.set(true);
            try {
                while (true) {
                    try {
                        release.await();
                        break;
                    } catch (InterruptedException ex) {
                        interrupted.countDown();
                    }
                }
                return new BuiltinToolHandler.HandlerResult("late", mapper.createObjectNode());
            } finally {
                workerExited.countDown();
            }
        });
        Runnable boundary = () -> {
            if (cancelled.get()) {
                throw cancellation;
            }
        };
        ToolExecutionCommand command = mcpCommand(
                mcpFrozen(schema, 5_000), mapper.readTree("{\"channel\":\"ALIPAY\"}"),
                NOW.plusSeconds(30), boundary);

        assertThatThrownBy(() -> mcpRuntime.execute(command)).isSameAs(cancellation);
        assertThat(interrupted.await(1, TimeUnit.SECONDS)).isTrue();
        assertThat(externalCalls.availablePermits()).isLessThan(externalCalls.capacity());
        ArgumentCaptor<ToolExecutionResult> failed = ArgumentCaptor.forClass(ToolExecutionResult.class);
        verify(logs).recordFailed(eq(100L), failed.capture());
        assertThat(failed.getValue().errorCode()).isEqualTo("TASK_BOUNDARY_ABORTED");
        verify(logs, never()).recordSuccess(any(), any());

        release.countDown();
        assertThat(workerExited.await(1, TimeUnit.SECONDS)).isTrue();
        awaitPermitsRestored();
        assertThat(externalCalls.availablePermits()).isEqualTo(externalCalls.capacity());
    }

    @Test
    void shouldSuspendWriteToolForApprovalAndMapApprovedTimeoutToOutcomeUnknownWithoutAutoRetry() throws Exception {
        JsonNode ticketSchema = mapper.readTree("""
                {"type":"object","properties":{
                  "orderNo":{"type":"string","minLength":1},
                  "issueType":{"type":"string","minLength":1},
                  "summary":{"type":"string","minLength":1}
                },"required":["orderNo","issueType","summary"],"additionalProperties":false}
                """);
        ToolDefinition writeDef = new ToolDefinition(
                300000000000000001L,
                "payment_issue_ticket_create",
                "Payment Issue Ticket Create",
                "Create ticket",
                "BUILTIN",
                ticketSchema,
                mapper.createObjectNode(),
                mapper.createObjectNode().put("handler", "paymentIssueTicketCreateTool")
                        .put("readonly", false)
                        .put("implementationVersion", "builtin-v1"),
                120,
                0,
                true,
                "HIGH",
                "ACTIVE",
                null,
                null,
                null,
                "IDEMPOTENT_WRITE"
        );
        ToolSnapshot writeFrozen = new ToolSnapshot(
                Long.toString(writeDef.id()),
                writeDef.toolCode(),
                writeDef.name(),
                writeDef.description(),
                ticketSchema,
                ToolSchemaFingerprint.sha256(ticketSchema),
                "builtin-v1",
                120,
                "BUILTIN",
                null,
                null,
                "IDEMPOTENT_WRITE",
                true,
                "HIGH"
        );
        JsonNode ticketArgs = mapper.readTree("""
                {"orderNo":"order_1024","issueType":"PAYMENT_TIMEOUT","summary":"Gateway timeout"}
                """);
        when(definitions.findActiveById(writeDef.id())).thenReturn(Optional.of(writeDef));

        // 1) Before approval, when approvalSuspensionSupported=true, runtime throws ToolApprovalRequiredException without running tool
        ToolExecutionCommand suspendCommand = ToolExecutionCommand.taskScopedSuspendable(
                writeDef.id(), 21L, 31L, 1L, 2L, snapshot(List.of(writeFrozen)),
                ticketArgs, NOW.plusSeconds(10), () -> { });
        assertThatThrownBy(() -> mcpRuntime.execute(suspendCommand))
                .isInstanceOf(ToolApprovalRequiredException.class);
        verify(logs, never()).recordRunning(any(), any(), any());
        verifyNoInteractions(executor);

        // 2) After approval, if write handler times out, runtime marks OUTCOME_UNKNOWN and does not retry
        CountDownLatch interrupted = new CountDownLatch(1);
        when(executor.execute(any(), any(), any())).thenAnswer(invocation -> {
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException ex) {
                interrupted.countDown();
                Thread.currentThread().interrupt();
            }
            return new BuiltinToolHandler.HandlerResult("late", mapper.createObjectNode());
        });

        ToolExecutionCommand.ApprovalExecutionGrant grant = new ToolExecutionCommand.ApprovalExecutionGrant(
                9001L,
                writeFrozen.inputSchemaHash(),
                ConfigCanonicalJson.sha256(ticketArgs),
                "task:21:step:31"
        );
        ToolExecutionCommand approvedCommand = ToolExecutionCommand.taskScopedApproved(
                writeDef.id(), 21L, 31L, 1L, 2L, snapshot(List.of(writeFrozen)),
                ticketArgs, NOW.plusSeconds(10), () -> { }, grant);
        assertThatThrownBy(() -> mcpRuntime.execute(approvedCommand))
                .isInstanceOfSatisfying(ToolTaskExecutionException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo("OUTCOME_UNKNOWN"));
        assertThat(interrupted.await(1, TimeUnit.SECONDS)).isTrue();
        ArgumentCaptor<ToolExecutionResult> failed = ArgumentCaptor.forClass(ToolExecutionResult.class);
        verify(logs).recordFailed(eq(100L), failed.capture());
        assertThat(failed.getValue().errorCode()).isEqualTo("OUTCOME_UNKNOWN");
        verify(executor, Mockito.times(1)).execute(any(), any(), any());
    }

    private void awaitPermitsRestored() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        while (externalCalls.availablePermits() != externalCalls.capacity()
                && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
    }

    private JsonNode mcpSchema() throws Exception {
        return mapper.readTree("""
                {"type":"object","properties":{"channel":{"type":"string","minLength":1,"maxLength":64}},
                 "required":["channel"],"additionalProperties":false}
                """);
    }

    private ToolSnapshot mcpFrozen(JsonNode schema, int timeoutMs) {
        return new ToolSnapshot(Long.toString(MCP_TOOL_ID), MCP_TOOL_CODE, "Payment channel status",
                "Frozen MCP description", schema, ToolSchemaFingerprint.sha256(schema), "mcp-v1",
                timeoutMs, "MCP", "901", "demo");
    }

    private ToolDefinition mcpDefinition(JsonNode schema, String implementation, int timeoutMs) {
        return new ToolDefinition(MCP_TOOL_ID, MCP_TOOL_CODE, "Payment channel status", "Current description",
                "MCP", schema, mapper.createObjectNode(),
                mapper.createObjectNode().put("readonly", true)
                        .put("remoteToolName", "payment_channel_status_query")
                        .put("implementationVersion", implementation),
                timeoutMs, 0, false, "MEDIUM", "ACTIVE", 901L, "demo", "Demo MCP");
    }

    private McpServer server(int timeoutMs) {
        McpServer server = new McpServer();
        server.setId(901L);
        server.setServerCode("demo");
        server.setTransportType("STREAMABLE_HTTP");
        server.setEndpointUrl("https://mcp.example.com/mcp");
        server.setAuthType("NONE");
        server.setTimeoutMs(timeoutMs);
        server.setStatus("ACTIVE");
        return server;
    }

    private ToolExecutionCommand mcpCommand(ToolSnapshot frozen, Instant deadlineAt, Runnable boundary) {
        return mcpCommand(frozen, arguments, deadlineAt, boundary);
    }

    private ToolExecutionCommand mcpCommand(ToolSnapshot frozen, JsonNode args, Instant deadlineAt,
            Runnable boundary) {
        return ToolExecutionCommand.taskScoped(MCP_TOOL_ID, 21L, 31L, 1L, 2L,
                snapshot(List.of(frozen)), args, deadlineAt, boundary);
    }

    private void assertSnapshotRejected(ToolSnapshot frozen) {
        assertThatThrownBy(() -> runtime.execute(command(frozen, NOW.plusSeconds(5), () -> { })))
                .isInstanceOfSatisfying(ToolTaskExecutionException.class,
                        ex -> assertThat(ex.errorCode()).isEqualTo("TOOL_SNAPSHOT_MISMATCH"));
    }

    private ToolExecutionCommand command(ToolSnapshot frozen, Instant deadlineAt, Runnable boundary) {
        return ToolExecutionCommand.taskScoped(11L, 21L, 31L, 1L, 2L,
                snapshot(List.of(frozen)), arguments, deadlineAt, boundary);
    }

    private ToolSnapshot frozen(JsonNode schema, String implementation, int timeoutMs) {
        return new ToolSnapshot("11", "order_query", "Frozen tool name", "Frozen description", schema,
                ToolSchemaFingerprint.sha256(schema), implementation, timeoutMs);
    }

    private AgentTaskExecutionSnapshot snapshot(List<ToolSnapshot> tools) {
        return new AgentTaskExecutionSnapshot("agent-task-snapshot-v1",
                new AgentSnapshot("2", "frozen prompt", "ACTIVE", 4, 2, 4096, 60),
                new RuntimeSnapshot("agent-decision-json-v2", "agent-runtime-rules-v2", "test"),
                new ChatModelSnapshot("test", "openai-compatible", "frozen-model", BigDecimal.ZERO,
                        BigDecimal.ONE, 32768, true),
                new RetrievalSnapshot(List.of(), 5, BigDecimal.ZERO, false), tools);
    }

    private ToolDefinition definition(JsonNode schema, String implementation, int timeoutMs) {
        return new ToolDefinition(11L, "order_query", "Current name", "Current description", "BUILTIN", schema,
                mapper.createObjectNode(), mapper.createObjectNode().put("handler", "orderQueryTool")
                        .put("readonly", true).put("implementationVersion", implementation),
                timeoutMs, 0, false, "MEDIUM", "ACTIVE");
    }
}
