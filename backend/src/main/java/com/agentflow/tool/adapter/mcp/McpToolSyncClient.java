package com.agentflow.tool.adapter.mcp;

import com.agentflow.infra.mcp.McpEndpointAuth;
import com.agentflow.infra.mcp.McpRemoteTool;
import com.agentflow.infra.mcp.StreamableHttpMcpClient;
import java.util.List;
import org.springframework.stereotype.Component;

/** Sync-facing facade so the tool module does not depend on the MCP transport directly. */
@Component
public class McpToolSyncClient {

    private final StreamableHttpMcpClient client;

    public McpToolSyncClient(StreamableHttpMcpClient client) {
        this.client = client;
    }

    public List<McpRemoteTool> listTools(
            String endpointUrl,
            McpEndpointAuth auth,
            int timeoutMs,
            int maxTools
    ) {
        return client.listTools(endpointUrl, auth, timeoutMs, maxTools);
    }
}
