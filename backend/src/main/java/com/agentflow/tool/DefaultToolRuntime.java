package com.agentflow.tool;

import com.agentflow.agent.configversion.ConfigCanonicalJson;
import com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot.ToolSnapshot;
import com.agentflow.agent.engine.TaskExecutionAbort;
import com.agentflow.agent.engine.TaskExternalCallDeadline;
import com.agentflow.agent.engine.TaskExecutionProperties;
import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.tool.adapter.mcp.McpToolExecutor;
import com.agentflow.tool.adapter.mcp.McpToolExecutor.McpExecutionTarget;
import com.agentflow.tool.policy.PolicyCheckLogService;
import com.agentflow.tool.policy.ToolApprovalRequiredException;
import com.agentflow.tool.policy.ToolPolicyBlockedException;
import com.agentflow.tool.policy.ToolPolicyDecision;
import com.agentflow.tool.policy.ToolPolicyEvaluation;
import com.agentflow.tool.policy.ToolPolicyEvaluator;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Synchronous runtime established in V27: resolve a visible database definition, validate
 * arguments, write a durable lifecycle log, route through the explicit built-in allowlist or the
 * controlled MCP adapter and standardize output. Persistent task calls enforce snapshot identity
 * and a bounded wait; standalone administrative calls retain their original synchronous behavior
 * and never execute external MCP calls. No automatic retry.
 */
@Service
public class DefaultToolRuntime implements ToolRuntime {
    private static final Logger log = LoggerFactory.getLogger(DefaultToolRuntime.class);

    private final ToolDefinitionService toolDefinitionService;
    private final ToolArgumentValidator toolArgumentValidator;
    private final ToolExecutorRouter toolExecutorRouter;
    private final McpToolExecutor mcpToolExecutor;
    private final ToolCallLogService toolCallLogService;
    private final ToolPolicyEvaluator toolPolicyEvaluator;
    private final PolicyCheckLogService policyCheckLogService;
    private final Clock clock;
    private final TaskExternalCallDeadline externalCalls;

    public DefaultToolRuntime(
            ToolDefinitionService toolDefinitionService,
            ToolArgumentValidator toolArgumentValidator,
            BuiltinToolExecutor builtinToolExecutor,
            ToolCallLogService toolCallLogService,
            Clock clock
    ) {
        this(toolDefinitionService, toolArgumentValidator,
                new ToolExecutorRouter(builtinToolExecutor, null), null,
                toolCallLogService, new ToolPolicyEvaluator(), null, clock,
                new TaskExternalCallDeadline(new TaskExecutionProperties()));
    }

    public DefaultToolRuntime(ToolDefinitionService toolDefinitionService,
            ToolArgumentValidator toolArgumentValidator, BuiltinToolExecutor builtinToolExecutor,
            ToolCallLogService toolCallLogService, Clock clock, TaskExternalCallDeadline externalCalls) {
        this(toolDefinitionService, toolArgumentValidator,
                new ToolExecutorRouter(builtinToolExecutor, null), null,
                toolCallLogService, new ToolPolicyEvaluator(), null, clock, externalCalls);
    }

    public DefaultToolRuntime(ToolDefinitionService toolDefinitionService,
            ToolArgumentValidator toolArgumentValidator, ToolExecutorRouter toolExecutorRouter,
            McpToolExecutor mcpToolExecutor, ToolCallLogService toolCallLogService, Clock clock,
            TaskExternalCallDeadline externalCalls) {
        this(toolDefinitionService, toolArgumentValidator, toolExecutorRouter, mcpToolExecutor,
                toolCallLogService, new ToolPolicyEvaluator(), null, clock, externalCalls);
    }

    @Autowired
    public DefaultToolRuntime(ToolDefinitionService toolDefinitionService,
            ToolArgumentValidator toolArgumentValidator, ToolExecutorRouter toolExecutorRouter,
            McpToolExecutor mcpToolExecutor, ToolCallLogService toolCallLogService,
            ToolPolicyEvaluator toolPolicyEvaluator, PolicyCheckLogService policyCheckLogService,
            Clock clock, TaskExternalCallDeadline externalCalls) {
        this.externalCalls = Objects.requireNonNull(externalCalls);
        this.toolDefinitionService = Objects.requireNonNull(
                toolDefinitionService,
                "toolDefinitionService must not be null"
        );
        this.toolArgumentValidator = Objects.requireNonNull(
                toolArgumentValidator,
                "toolArgumentValidator must not be null"
        );
        this.toolExecutorRouter = Objects.requireNonNull(
                toolExecutorRouter,
                "toolExecutorRouter must not be null"
        );
        this.mcpToolExecutor = mcpToolExecutor;
        this.toolCallLogService = Objects.requireNonNull(
                toolCallLogService,
                "toolCallLogService must not be null"
        );
        this.toolPolicyEvaluator = Objects.requireNonNull(
                toolPolicyEvaluator,
                "toolPolicyEvaluator must not be null"
        );
        this.policyCheckLogService = policyCheckLogService;
        this.clock = Objects.requireNonNull(clock, "clock must not be null");
    }

    @Override
    public ToolExecutionResult execute(ToolExecutionCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        if (command.taskId() != null) {
            if (command.taskScope() == null) {
                throw new IllegalArgumentException("Persistent tool execution requires a complete task snapshot");
            }
            return executeTask(command);
        }
        return executeStandalone(command);
    }

    @Override
    public void validateTaskSnapshot(ToolExecutionCommand command) {
        Objects.requireNonNull(command, "command must not be null");
        if (command.taskId() == null || command.taskScope() == null) {
            throw new IllegalArgumentException("Persistent tool execution requires a complete task snapshot");
        }
        checkTaskBoundary(command);
        List<ToolSnapshot> matches = command.taskScope().snapshot().tools().stream()
                .filter(tool -> command.toolId().toString().equals(tool.toolId()))
                .toList();
        if (matches.size() != 1) {
            throw taskFailure("TOOL_SNAPSHOT_MISMATCH",
                    "Tool is not uniquely present in the execution snapshot");
        }
        ToolDefinition current = toolDefinitionService.findActiveById(command.toolId()).orElse(null);
        ToolSnapshot frozen = matches.getFirst();
        resolveTaskTool(current, frozen);
        try {
            toolArgumentValidator.validate(frozen.inputSchema(), command.arguments());
        } catch (ToolArgumentValidationException ex) {
            throw new BusinessException(ErrorCode.TOOL_ARGUMENT_INVALID);
        }
        ToolPolicyEvaluation evaluation = toolPolicyEvaluator.evaluate(current, frozen, command.arguments());
        if (evaluation.decision() == ToolPolicyDecision.BLOCK
                || evaluation.decision() == ToolPolicyDecision.REQUIRE_APPROVAL) {
            throw new ToolPolicyBlockedException(evaluation);
        }
        checkTaskBoundary(command);
    }

    private ToolExecutionResult executeStandalone(ToolExecutionCommand command) {
        long startedNanos = System.nanoTime();
        OffsetDateTime startedAt = OffsetDateTime.now(clock);

        ToolDefinition tool = toolDefinitionService.findActiveById(command.toolId())
                .orElseThrow(() -> new BusinessException(ErrorCode.TOOL_NOT_FOUND));

        if (!"BUILTIN".equals(tool.type())
                || ToolSideEffectClass.fromNullable(tool.effectiveSideEffectClass()).isWrite()
                || tool.requiresConfirmation()) {
            ToolExecutionResult rejected = ToolExecutionResult.failure(
                    tool.toolCode(),
                    ErrorCode.COMMON_PARAM_INVALID.getCode(),
                    "Standalone tool test only supports read-only BUILTIN tools",
                    elapsedMillis(startedNanos)
            );
            toolCallLogService.recordRejected(tool, command, rejected, startedAt);
            throw new BusinessException(
                    ErrorCode.COMMON_PARAM_INVALID,
                    "Standalone tool test only supports read-only BUILTIN tools"
            );
        }

        try {
            toolArgumentValidator.validate(tool.inputSchema(), command.arguments());
        } catch (ToolArgumentValidationException ex) {
            ToolExecutionResult rejected = ToolExecutionResult.failure(
                    tool.toolCode(),
                    ErrorCode.TOOL_ARGUMENT_INVALID.getCode(),
                    ErrorCode.TOOL_ARGUMENT_INVALID.getMessage(),
                    elapsedMillis(startedNanos)
            );
            toolCallLogService.recordRejected(tool, command, rejected, startedAt);
            throw new BusinessException(ErrorCode.TOOL_ARGUMENT_INVALID);
        }

        Long callId = toolCallLogService.recordRunning(tool, command, startedAt);
        BuiltinToolHandler.HandlerResult handlerResult;
        try {
            handlerResult = toolExecutorRouter.execute(
                    tool,
                    command.arguments()
            );
        } catch (BusinessException ex) {
            ToolExecutionResult failed = ToolExecutionResult.failure(
                    tool.toolCode(),
                    ex.getErrorCode().getCode(),
                    ex.getErrorCode().getMessage(),
                    elapsedMillis(startedNanos)
            );
            toolCallLogService.recordFailed(callId, failed);
            throw ex;
        } catch (Exception ex) {
            log.error("Built-in tool execution failed: toolCode={}, callId={}", tool.toolCode(), callId, ex);
            ToolExecutionResult failed = ToolExecutionResult.failure(
                    tool.toolCode(),
                    ErrorCode.TOOL_EXECUTION_FAILED.getCode(),
                    ErrorCode.TOOL_EXECUTION_FAILED.getMessage(),
                    elapsedMillis(startedNanos)
            );
            toolCallLogService.recordFailed(callId, failed);
            throw new BusinessException(ErrorCode.TOOL_EXECUTION_FAILED);
        }

        ToolExecutionResult success = ToolExecutionResult.success(
                tool.toolCode(),
                handlerResult.summary(),
                handlerResult.data(),
                elapsedMillis(startedNanos)
        );
        // Audit finalization is outside the handler catch boundary. If this write fails, the
        // handler did not fail and must not be misreported or followed by a contradictory FAILED
        // update attempt.
        toolCallLogService.recordSuccess(callId, success);
        return success;
    }

    private ToolExecutionResult executeTask(ToolExecutionCommand command) {
        long startedNanos = System.nanoTime();
        OffsetDateTime startedAt = OffsetDateTime.now(clock);
        List<ToolSnapshot> matches = command.taskScope().snapshot().tools().stream()
                .filter(tool -> command.toolId().toString().equals(tool.toolId()))
                .toList();
        ToolDefinition current = toolDefinitionService.findActiveById(command.toolId()).orElse(null);
        if (matches.size() != 1) {
            ToolTaskExecutionException failure = taskFailure("TOOL_SNAPSHOT_MISMATCH",
                    "Tool is not uniquely present in the execution snapshot");
            if (current != null) {
                rejectTask(current, command, failure, startedAt, startedNanos);
            }
            throw failure;
        }
        ToolSnapshot frozen = matches.getFirst();
        ToolDefinition executionTool = provisionalDefinition(command.toolId(), frozen, current);
        McpExecutionTarget mcpTarget = null;
        try {
            checkTaskBoundary(command);
            if ("MCP".equals(frozen.effectiveToolType())) {
                mcpTarget = resolveMcpTarget(current, frozen);
                executionTool = mcpFrozenDefinition(command.toolId(), frozen, current, mcpTarget);
                toolArgumentValidator.validate(frozen.inputSchema(), command.arguments());
            } else if ("BUILTIN".equals(frozen.effectiveToolType())) {
                validateBuiltinTaskTool(current, frozen);
                toolArgumentValidator.validate(frozen.inputSchema(), command.arguments());
            } else {
                throw taskFailure("TOOL_SNAPSHOT_MISMATCH", "Tool type is unsupported");
            }
        } catch (ToolArgumentValidationException ex) {
            BusinessException failure = new BusinessException(ErrorCode.TOOL_ARGUMENT_INVALID);
            rejectTask(executionTool, command, failure, startedAt, startedNanos);
            throw failure;
        } catch (RuntimeException ex) {
            rejectTask(executionTool, command, ex, startedAt, startedNanos);
            throw ex;
        }

        // Policy evaluation strictly follows hard validation and precedes executor invocation.
        ToolPolicyEvaluation evaluation = toolPolicyEvaluator.evaluate(current, frozen, command.arguments());
        ToolExecutionCommand.ApprovalExecutionGrant grant = command.taskScope().approvalGrant();
        if (grant != null) {
            // Verify approval grant matches the frozen schema & arguments and policy still permits execution.
            String currentArgsHash = ConfigCanonicalJson.sha256(
                    command.arguments() == null ? JsonNodeFactory.instance.objectNode() : command.arguments()
            );
            if (!grant.inputSchemaHash().equals(frozen.inputSchemaHash())
                    || !grant.argumentsHash().equals(currentArgsHash)) {
                BusinessException changed = new BusinessException(ErrorCode.TOOL_DEFINITION_CHANGED);
                rejectTask(executionTool, command, changed, startedAt, startedNanos);
                throw changed;
            }
            if (evaluation.decision() == ToolPolicyDecision.BLOCK) {
                if (policyCheckLogService != null) {
                    policyCheckLogService.recordIndependent(
                            command.taskId(),
                            command.stepId(),
                            executionTool.id(),
                            executionTool.toolCode(),
                            evaluation
                    );
                }
                ToolPolicyBlockedException blocked = new ToolPolicyBlockedException(evaluation);
                rejectTask(executionTool, command, blocked, startedAt, startedNanos);
                throw blocked;
            }
        } else {
            if (evaluation.decision() == ToolPolicyDecision.REQUIRE_APPROVAL
                    && command.taskScope().approvalSuspensionSupported()) {
                // Caller commits policy_check_log, approval_request, WAITING_APPROVAL, and APPROVAL_REQUIRED atomically.
                throw new ToolApprovalRequiredException(executionTool, frozen, evaluation, command.arguments());
            }
            if (policyCheckLogService != null) {
                policyCheckLogService.recordIndependent(
                        command.taskId(),
                        command.stepId(),
                        executionTool.id(),
                        executionTool.toolCode(),
                        evaluation
                );
            }
            if (evaluation.decision() == ToolPolicyDecision.BLOCK
                    || evaluation.decision() == ToolPolicyDecision.REQUIRE_APPROVAL) {
                ToolPolicyBlockedException blocked = new ToolPolicyBlockedException(evaluation);
                rejectTask(executionTool, command, blocked, startedAt, startedNanos);
                throw blocked;
            }
        }

        Long callId = toolCallLogService.recordRunning(executionTool, command, startedAt);
        BuiltinToolHandler.HandlerResult handlerResult;
        try {
            checkTaskBoundary(command);
            handlerResult = executeWithinTaskDeadline(command, executionTool, mcpTarget);
            checkTaskBoundary(command);
        } catch (RuntimeException ex) {
            toolCallLogService.recordFailed(callId, failureResult(executionTool, ex, startedNanos));
            // Cancellation/deadline signals thrown by the shared boundary must retain identity.
            throw ex;
        }
        ToolExecutionResult success = ToolExecutionResult.success(executionTool.toolCode(),
                handlerResult.summary(), handlerResult.data(), elapsedMillis(startedNanos));
        toolCallLogService.recordSuccess(callId, success);
        return success;
    }

    @Override
    public void recordApprovalRejected(ToolExecutionCommand command, String safeReason) {
        Objects.requireNonNull(command, "command must not be null");
        if (command.taskId() == null || command.taskScope() == null) {
            throw new IllegalArgumentException("Approval rejection audit requires task scope");
        }
        ToolSnapshot frozen = command.taskScope().snapshot().tools().stream()
                .filter(tool -> command.toolId().toString().equals(tool.toolId()))
                .findFirst()
                .orElseThrow(() -> taskFailure("TOOL_SNAPSHOT_MISMATCH",
                        "Tool is not present in the execution snapshot"));
        ToolDefinition current = toolDefinitionService.findActiveById(command.toolId()).orElse(null);
        ToolDefinition executionTool = provisionalDefinition(command.toolId(), frozen, current);
        String reason = safeReason == null || safeReason.isBlank()
                ? ErrorCode.TOOL_APPROVAL_REJECTED.getMessage()
                : safeReason;
        ToolExecutionResult rejected = ToolExecutionResult.failure(
                executionTool.toolCode(),
                ErrorCode.TOOL_APPROVAL_REJECTED.getCode(),
                reason,
                0
        );
        toolCallLogService.recordRejected(executionTool, command, rejected, OffsetDateTime.now(clock));
    }

    private BuiltinToolHandler.HandlerResult executeWithinTaskDeadline(
            ToolExecutionCommand command, ToolDefinition tool, McpExecutionTarget mcpTarget
    ) {
        var toolDeadline = clock.instant().plusMillis(tool.timeoutMs());
        var deadline = toolDeadline.isBefore(command.taskScope().deadlineAt())
                ? toolDeadline : command.taskScope().deadlineAt();
        int remainingTimeoutMs = (int) Math.max(1L, Math.min(tool.timeoutMs(),
                Duration.between(clock.instant(), deadline).toMillis()));
        boolean isWriteTool = ToolSideEffectClass.fromNullable(tool.effectiveSideEffectClass()).isWrite();
        BuiltinToolExecutionContext builtinContext = isWriteTool
                ? new BuiltinToolExecutionContext(
                        command.taskScope().userId(),
                        command.taskId(),
                        command.stepId(),
                        command.taskScope().approvalGrant() != null
                                ? command.taskScope().approvalGrant().idempotencyKey()
                                : "task:" + command.taskId() + ":step:" + command.stepId()
                )
                : null;
        return externalCalls.call(() -> {
            Thread worker = Thread.currentThread();
            String previousName = worker.getName();
            worker.setName("agent-tool-" + command.taskId());
            try {
                checkTaskBoundary(command);
                try {
                    if (mcpTarget != null) {
                        return toolExecutorRouter.executeMcp(tool, mcpTarget, command.arguments(),
                                remainingTimeoutMs, () -> {
                                    externalCalls.checkCurrentWorkBoundary();
                                    checkTaskBoundary(command);
                                });
                    }
                    return builtinContext == null
                            ? toolExecutorRouter.execute(tool, command.arguments())
                            : toolExecutorRouter.execute(tool, command.arguments(), builtinContext);
                } catch (BusinessException ex) {
                    throw ex;
                } catch (ToolTaskExecutionException ex) {
                    throw ex;
                } catch (TaskExecutionAbort ex) {
                    throw ex;
                } catch (Exception ex) {
                    // Only safe identifiers are diagnostic; raw handler/provider responses are not logged.
                    log.error("Task tool execution failed: taskId={}, toolCode={}",
                            command.taskId(), tool.toolCode());
                    throw taskFailure("TOOL_EXECUTION_FAILED", "Tool execution failed");
                }
            } finally {
                worker.setName(previousName);
            }
        }, deadline, clock, () -> checkTaskBoundary(command), ignored -> { },
                () -> isWriteTool
                        ? taskFailure("OUTCOME_UNKNOWN",
                                "Write tool timed out; remote outcome is unknown and automatic retry is disabled")
                        : taskFailure("TOOL_TIMEOUT", "Tool deadline exceeded"),
                () -> isWriteTool
                        ? taskFailure("OUTCOME_UNKNOWN",
                                "Write tool execution was interrupted; remote outcome is unknown and automatic retry is disabled")
                        : taskFailure("AGENT_EXECUTION_INTERRUPTED", "Task tool execution was interrupted"));
    }

    private void checkTaskBoundary(ToolExecutionCommand command) {
        command.taskScope().checkBoundary().run();
        if (!clock.instant().isBefore(command.taskScope().deadlineAt())) {
            throw taskFailure("TOOL_TIMEOUT", "Task deadline exceeded");
        }
    }

    private McpExecutionTarget resolveMcpTarget(ToolDefinition current, ToolSnapshot frozen) {
        if (current == null || !"ACTIVE".equals(current.status())) {
            throw new BusinessException(ErrorCode.TOOL_NOT_FOUND);
        }
        if (mcpToolExecutor == null) {
            throw new BusinessException(ErrorCode.TOOL_DEFINITION_CHANGED);
        }
        return mcpToolExecutor.validateAndResolveTarget(current, frozen);
    }

    private void resolveTaskTool(ToolDefinition current, ToolSnapshot frozen) {
        if ("MCP".equals(frozen.effectiveToolType())) {
            resolveMcpTarget(current, frozen);
            return;
        }
        validateBuiltinTaskTool(current, frozen);
    }

    private static void validateBuiltinTaskTool(ToolDefinition current, ToolSnapshot frozen) {
        if (current == null || !"ACTIVE".equals(current.status())) {
            throw new BusinessException(ErrorCode.TOOL_NOT_FOUND);
        }
        String expectedHandler = TASK_HANDLERS.get(frozen.toolCode());
        JsonNode config = current.config();
        String effectiveSideEffect = current.effectiveSideEffectClass();
        boolean readonlyFlag = config != null && config.isObject() && config.path("readonly").asBoolean(false);
        boolean sideEffectConsistent = ToolSideEffectClass.READ_ONLY.name().equals(effectiveSideEffect)
                ? readonlyFlag
                : !readonlyFlag;
        if (!"BUILTIN".equals(current.type())
                || !current.toolCode().equals(frozen.toolCode())
                || expectedHandler == null
                || config == null || !config.isObject()
                || !expectedHandler.equals(config.path("handler").asText())
                || !effectiveSideEffect.equals(frozen.effectiveSideEffectClass())
                || !sideEffectConsistent
                || current.requiresConfirmation() != frozen.effectiveRequiresConfirmation()
                || current.timeoutMs() <= 0 || frozen.timeoutMs() <= 0
                || !"builtin-v1".equals(frozen.implementationVersion())
                || (config.has("implementationVersion")
                    && !"builtin-v1".equals(config.path("implementationVersion").asText()))
                || current.inputSchema() == null || !current.inputSchema().isObject()
                || !ToolSchemaFingerprint.sha256(frozen.inputSchema()).equals(frozen.inputSchemaHash())
                || !ToolSchemaFingerprint.sha256(current.inputSchema()).equals(frozen.inputSchemaHash())) {
            throw taskFailure("TOOL_SNAPSHOT_MISMATCH", "Tool no longer matches the execution snapshot");
        }
    }

    private static final Map<String, String> TASK_HANDLERS = Map.of(
            "order_query", "orderQueryTool",
            "payment_log_query", "paymentLogQueryTool",
            "payment_issue_ticket_create", "paymentIssueTicketCreateTool"
    );

    private static ToolDefinition provisionalDefinition(
            Long toolId, ToolSnapshot frozen, ToolDefinition current
    ) {
        if ("MCP".equals(frozen.effectiveToolType())) {
            return mcpFrozenDefinition(toolId, frozen, current, null);
        }
        return frozenDefinition(toolId, frozen, current);
    }

    private static ToolDefinition frozenDefinition(Long toolId, ToolSnapshot frozen, ToolDefinition current) {
        var config = JsonNodeFactory.instance.objectNode();
        String handler = TASK_HANDLERS.get(frozen.toolCode());
        if (handler != null) {
            config.put("handler", handler);
        }
        config.put("readonly", ToolSideEffectClass.READ_ONLY.name().equals(frozen.effectiveSideEffectClass()));
        config.put("implementationVersion", frozen.implementationVersion());
        int timeoutMs = current == null ? frozen.timeoutMs()
                : Math.min(frozen.timeoutMs(), current.timeoutMs());
        return new ToolDefinition(toolId, frozen.toolCode(), frozen.name(), frozen.description(),
                "BUILTIN", frozen.inputSchema(), JsonNodeFactory.instance.objectNode(), config,
                timeoutMs, 0, frozen.effectiveRequiresConfirmation(), frozen.effectivePermissionLevel(), "ACTIVE",
                null, null, null, frozen.effectiveSideEffectClass());
    }

    private static ToolDefinition mcpFrozenDefinition(
            Long toolId, ToolSnapshot frozen, ToolDefinition current, McpExecutionTarget target
    ) {
        var config = JsonNodeFactory.instance.objectNode();
        config.put("readonly", true);
        config.put("implementationVersion", frozen.implementationVersion());
        if (frozen.mcpServerId() != null) {
            config.put("mcpServerId", frozen.mcpServerId());
        }
        if (frozen.mcpServerCode() != null) {
            config.put("mcpServerCode", frozen.mcpServerCode());
        }
        int timeoutMs;
        if (target != null) {
            timeoutMs = target.effectiveToolAndServerTimeoutMs();
        } else {
            timeoutMs = frozen.timeoutMs();
            if (current != null) {
                timeoutMs = Math.min(timeoutMs, current.timeoutMs());
            }
        }
        Long mcpServerId = null;
        if (frozen.mcpServerId() != null) {
            try {
                mcpServerId = Long.valueOf(frozen.mcpServerId());
            } catch (NumberFormatException ignored) {
                // Defensive: validated MCP snapshots always carry a positive numeric id.
            }
        }
        return new ToolDefinition(toolId, frozen.toolCode(), frozen.name(), frozen.description(),
                "MCP", frozen.inputSchema(), JsonNodeFactory.instance.objectNode(), config,
                timeoutMs, 0, false, "MEDIUM", "ACTIVE",
                mcpServerId, frozen.mcpServerCode(), null);
    }

    private void rejectTask(ToolDefinition tool, ToolExecutionCommand command, RuntimeException failure,
                            OffsetDateTime startedAt, long startedNanos) {
        toolCallLogService.recordRejected(tool, command, failureResult(tool, failure, startedNanos), startedAt);
    }

    private static ToolExecutionResult failureResult(ToolDefinition tool, RuntimeException failure,
                                                     long startedNanos) {
        String code;
        String message;
        if (failure instanceof ToolPolicyBlockedException blocked) {
            code = blocked.getErrorCode().getCode();
            message = blocked.evaluation().safeReason();
        } else if (failure instanceof BusinessException business) {
            code = business.getErrorCode().getCode();
            message = business.getErrorCode().getMessage();
        } else if (failure instanceof ToolTaskExecutionException task) {
            code = task.errorCode();
            message = task.getMessage();
        } else {
            code = "TASK_BOUNDARY_ABORTED";
            message = "Task boundary interrupted tool execution";
        }
        return ToolExecutionResult.failure(tool.toolCode(), code, message, elapsedMillis(startedNanos));
    }

    private static ToolTaskExecutionException taskFailure(String code, String message) {
        return new ToolTaskExecutionException(code, message);
    }

    private static int elapsedMillis(long startedNanos) {
        long elapsedNanos = Math.max(0L, System.nanoTime() - startedNanos);
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(elapsedNanos);
        return (int) Math.min(Integer.MAX_VALUE, elapsedMillis);
    }
}
