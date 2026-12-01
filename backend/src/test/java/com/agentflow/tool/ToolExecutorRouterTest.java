package com.agentflow.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.agentflow.mcp.model.McpServer;
import com.agentflow.tool.adapter.mcp.McpToolExecutor;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class ToolExecutorRouterTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void shouldRouteBuiltinDefinitionsToTheBuiltinExecutor() throws Exception {
        BuiltinToolExecutor builtinExecutor = mock(BuiltinToolExecutor.class);
        McpToolExecutor mcpToolExecutor = mock(McpToolExecutor.class);
        ToolDefinition definition = definition("BUILTIN");
        JsonNode arguments = objectMapper.createObjectNode().put("orderNo", "o-1");
        BuiltinToolHandler.HandlerResult expected = new BuiltinToolHandler.HandlerResult(
                "summary",
                objectMapper.createObjectNode()
        );
        when(builtinExecutor.execute(definition, arguments)).thenReturn(expected);
        ToolExecutorRouter router = new ToolExecutorRouter(builtinExecutor, mcpToolExecutor);

        BuiltinToolHandler.HandlerResult result = router.execute(definition, arguments);

        assertThat(result).isSameAs(expected);
        verify(builtinExecutor).execute(definition, arguments);
        verifyNoInteractions(mcpToolExecutor);
    }

    @Test
    void shouldRejectNonBuiltinDefinitionsOnTheBuiltinPath() throws Exception {
        BuiltinToolExecutor builtinExecutor = mock(BuiltinToolExecutor.class);
        McpToolExecutor mcpToolExecutor = mock(McpToolExecutor.class);
        ToolExecutorRouter router = new ToolExecutorRouter(builtinExecutor, mcpToolExecutor);

        assertThatThrownBy(() -> router.execute(
                definition("MCP"),
                objectMapper.createObjectNode()
        )).isInstanceOf(IllegalStateException.class);

        verifyNoInteractions(builtinExecutor, mcpToolExecutor);
    }

    @Test
    void shouldRouteMcpExecutionToTheMcpExecutor() throws Exception {
        BuiltinToolExecutor builtinExecutor = mock(BuiltinToolExecutor.class);
        McpToolExecutor mcpToolExecutor = mock(McpToolExecutor.class);
        ToolDefinition definition = definition("MCP");
        JsonNode arguments = objectMapper.createObjectNode().put("channel", "ALIPAY");
        McpToolExecutor.McpExecutionTarget target =
                new McpToolExecutor.McpExecutionTarget(server(), "remote_tool", 1000);
        Runnable boundary = () -> {
        };
        BuiltinToolHandler.HandlerResult expected = new BuiltinToolHandler.HandlerResult(
                "summary",
                objectMapper.createObjectNode()
        );
        when(mcpToolExecutor.execute(definition, target, arguments, 1000, boundary))
                .thenReturn(expected);
        ToolExecutorRouter router = new ToolExecutorRouter(builtinExecutor, mcpToolExecutor);

        BuiltinToolHandler.HandlerResult result =
                router.executeMcp(definition, target, arguments, 1000, boundary);

        assertThat(result).isSameAs(expected);
        verify(mcpToolExecutor).execute(definition, target, arguments, 1000, boundary);
        verifyNoInteractions(builtinExecutor);
    }

    @Test
    void shouldFailWhenTheMcpExecutorIsNotAvailable() throws Exception {
        BuiltinToolExecutor builtinExecutor = mock(BuiltinToolExecutor.class);
        ToolExecutorRouter router = new ToolExecutorRouter(builtinExecutor, null);
        McpToolExecutor.McpExecutionTarget target =
                new McpToolExecutor.McpExecutionTarget(server(), "remote_tool", 1000);

        assertThatThrownBy(() -> router.executeMcp(
                definition("MCP"),
                target,
                objectMapper.createObjectNode(),
                1000,
                null
        )).isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("MCP executor");

        verifyNoInteractions(builtinExecutor);
    }

    private ToolDefinition definition(String type) throws Exception {
        return new ToolDefinition(
                270000000000000001L,
                "order_query",
                "Order Query",
                "description",
                type,
                objectMapper.readTree("{\"type\":\"object\"}"),
                objectMapper.createObjectNode(),
                objectMapper.readTree("{\"handler\":\"orderQueryTool\",\"readonly\":true}"),
                3000,
                0,
                false,
                "MEDIUM",
                "ACTIVE"
        );
    }

    private McpServer server() {
        McpServer server = new McpServer();
        server.setId(1L);
        server.setServerCode("demo-mcp");
        server.setTransportType("STREAMABLE_HTTP");
        server.setEndpointUrl("https://mcp.example.com/mcp");
        server.setAuthType("NONE");
        server.setTimeoutMs(4000);
        server.setStatus("ACTIVE");
        return server;
    }
}
