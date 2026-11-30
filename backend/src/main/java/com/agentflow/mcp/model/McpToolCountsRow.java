package com.agentflow.mcp.model;

/** Aggregate projection of MCP tool audit counts grouped by {@code mcp_server_id}. */
public class McpToolCountsRow {
    private Long mcpServerId;
    private long total;
    private long active;
    private long disabled;
    private long drifted;
    private long missing;

    public Long getMcpServerId() {
        return mcpServerId;
    }

    public void setMcpServerId(Long mcpServerId) {
        this.mcpServerId = mcpServerId;
    }

    public long getTotal() {
        return total;
    }

    public void setTotal(long total) {
        this.total = total;
    }

    public long getActive() {
        return active;
    }

    public void setActive(long active) {
        this.active = active;
    }

    public long getDisabled() {
        return disabled;
    }

    public void setDisabled(long disabled) {
        this.disabled = disabled;
    }

    public long getDrifted() {
        return drifted;
    }

    public void setDrifted(long drifted) {
        this.drifted = drifted;
    }

    public long getMissing() {
        return missing;
    }

    public void setMissing(long missing) {
        this.missing = missing;
    }
}
