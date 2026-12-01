package com.agentflow.tool.adapter.mcp;

import com.agentflow.infra.mcp.McpEndpointAuth;
import com.agentflow.infra.mcp.McpToolCallResponse;
import com.agentflow.infra.mcp.StreamableHttpMcpClient;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.Objects;
import org.springframework.stereotype.Component;

/** Thin tool-side wrapper around the Streamable HTTP transport. */
@Component
public class McpToolCallClient {

    private final StreamableHttpMcpClient client;

    public McpToolCallClient(StreamableHttpMcpClient client) {
        this.client = Objects.requireNonNull(client, "client must not be null");
    }

    public McpToolCallResponse callTool(
            String endpointUrl,
            McpEndpointAuth auth,
            String remoteToolName,
            JsonNode arguments,
            int timeoutMs,
            Runnable boundaryCheck
    ) {
        return client.callTool(endpointUrl, auth, remoteToolName, arguments, timeoutMs, boundaryCheck);
    }
}
