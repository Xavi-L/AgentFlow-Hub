package com.agentflow.agent.binding.model;

/** Internal tool-definition projection for immutable task snapshot construction. */
public class BoundToolDefinitionRow {
    private Long toolId;
    private String toolCode;
    private String name;
    private String description;
    private String inputSchemaJson;
    private String configJson;
    private Integer timeoutMs;
    private String type;
    private Long mcpServerId;
    private String mcpServerCode;
    private Integer mcpServerTimeoutMs;
    private Integer retryCount;
    private Boolean requiresConfirmation;
    private String permissionLevel;
    private String sideEffectClass;

    public Long getToolId() { return toolId; }
    public void setToolId(Long toolId) { this.toolId = toolId; }
    public String getToolCode() { return toolCode; }
    public void setToolCode(String toolCode) { this.toolCode = toolCode; }
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
    public String getInputSchemaJson() { return inputSchemaJson; }
    public void setInputSchemaJson(String inputSchemaJson) { this.inputSchemaJson = inputSchemaJson; }
    public String getConfigJson() { return configJson; }
    public void setConfigJson(String configJson) { this.configJson = configJson; }
    public Integer getTimeoutMs() { return timeoutMs; }
    public void setTimeoutMs(Integer timeoutMs) { this.timeoutMs = timeoutMs; }
    public String getType() { return type; }
    public void setType(String type) { this.type = type; }
    public Long getMcpServerId() { return mcpServerId; }
    public void setMcpServerId(Long mcpServerId) { this.mcpServerId = mcpServerId; }
    public String getMcpServerCode() { return mcpServerCode; }
    public void setMcpServerCode(String mcpServerCode) { this.mcpServerCode = mcpServerCode; }
    public Integer getMcpServerTimeoutMs() { return mcpServerTimeoutMs; }
    public void setMcpServerTimeoutMs(Integer mcpServerTimeoutMs) { this.mcpServerTimeoutMs = mcpServerTimeoutMs; }
    public Integer getRetryCount() { return retryCount; }
    public void setRetryCount(Integer retryCount) { this.retryCount = retryCount; }
    public Boolean getRequiresConfirmation() { return requiresConfirmation; }
    public void setRequiresConfirmation(Boolean requiresConfirmation) {
        this.requiresConfirmation = requiresConfirmation;
    }
    public String getPermissionLevel() { return permissionLevel; }
    public void setPermissionLevel(String permissionLevel) { this.permissionLevel = permissionLevel; }
    public String getSideEffectClass() { return sideEffectClass; }
    public void setSideEffectClass(String sideEffectClass) { this.sideEffectClass = sideEffectClass; }
}
