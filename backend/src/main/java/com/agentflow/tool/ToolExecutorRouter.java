package com.agentflow.tool;

import com.agentflow.tool.adapter.mcp.McpToolExecutor;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Objects;
import org.springframework.stereotype.Component;

/** Explicit BUILTIN/MCP dispatch boundary owned by {@code ToolRuntime}. */
@Component
public class ToolExecutorRouter {

    private final BuiltinToolExecutor builtinToolExecutor;
    private final McpToolExecutor mcpToolExecutor;

    public ToolExecutorRouter(
            BuiltinToolExecutor builtinToolExecutor,
            McpToolExecutor mcpToolExecutor
    ) {
        this.builtinToolExecutor = Objects.requireNonNull(
                builtinToolExecutor,
                "builtinToolExecutor must not be null"
        );
        this.mcpToolExecutor = mcpToolExecutor;
    }

    public BuiltinToolHandler.HandlerResult execute(ToolDefinition tool, JsonNode arguments) {
        return execute(tool, arguments, null);
    }

    public BuiltinToolHandler.HandlerResult execute(
            ToolDefinition tool,
            JsonNode arguments,
            BuiltinToolExecutionContext context
    ) {
        if ("BUILTIN".equals(tool.type())) {
            return context == null
                    ? builtinToolExecutor.execute(tool, arguments)
                    : builtinToolExecutor.execute(tool, arguments, context);
        }
        throw new IllegalStateException("The router only supports BUILTIN definitions here");
    }

    public BuiltinToolHandler.HandlerResult executeMcp(
            ToolDefinition tool,
            McpToolExecutor.McpExecutionTarget target,
            JsonNode arguments,
            int remainingTimeoutMs,
            Runnable boundaryCheck
    ) {
        if (mcpToolExecutor == null) {
            throw new IllegalStateException("The MCP executor is not available");
        }
        return mcpToolExecutor.execute(
                tool,
                target,
                arguments,
                remainingTimeoutMs,
                boundaryCheck
        );
    }
}
