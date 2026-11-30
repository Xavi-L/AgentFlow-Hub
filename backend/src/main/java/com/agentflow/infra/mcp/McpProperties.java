package com.agentflow.infra.mcp;

import jakarta.validation.constraints.Min;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/**
 * Deployment-owned MCP safety limits. Defaults are intentionally strict: HTTPS is required,
 * loopback is denied, and the allowlist is empty so every endpoint is denied until configured.
 */
@Validated
@ConfigurationProperties(prefix = "agentflow.mcp")
public class McpProperties {

    private boolean requireHttps = true;
    private boolean allowLoopbackForLocal = false;
    private List<String> allowedHosts = List.of();
    @Min(1024)
    private int maxResponseBytes = 262144;
    @Min(500)
    private int connectTimeoutMs = 3000;
    private Map<String, String> secrets = Map.of();

    public boolean isRequireHttps() {
        return requireHttps;
    }

    public void setRequireHttps(boolean requireHttps) {
        this.requireHttps = requireHttps;
    }

    public boolean isAllowLoopbackForLocal() {
        return allowLoopbackForLocal;
    }

    public void setAllowLoopbackForLocal(boolean allowLoopbackForLocal) {
        this.allowLoopbackForLocal = allowLoopbackForLocal;
    }

    public List<String> getAllowedHosts() {
        return allowedHosts;
    }

    public void setAllowedHosts(List<String> allowedHosts) {
        List<String> normalized = new ArrayList<>();
        if (allowedHosts != null) {
            for (String entry : allowedHosts) {
                if (entry == null) {
                    continue;
                }
                String trimmed = entry.trim();
                if (!trimmed.isEmpty()) {
                    normalized.add(trimmed);
                }
            }
        }
        this.allowedHosts = List.copyOf(normalized);
    }

    public int getMaxResponseBytes() {
        return maxResponseBytes;
    }

    public void setMaxResponseBytes(int maxResponseBytes) {
        this.maxResponseBytes = maxResponseBytes;
    }

    public int getConnectTimeoutMs() {
        return connectTimeoutMs;
    }

    public void setConnectTimeoutMs(int connectTimeoutMs) {
        this.connectTimeoutMs = connectTimeoutMs;
    }

    public Map<String, String> getSecrets() {
        return secrets;
    }

    public void setSecrets(Map<String, String> secrets) {
        Map<String, String> normalized = new LinkedHashMap<>();
        if (secrets != null) {
            secrets.forEach((key, value) -> {
                if (key != null && value != null) {
                    normalized.put(key, value);
                }
            });
        }
        this.secrets = Map.copyOf(normalized);
    }
}
