package com.agentflow.agent.approval;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;
import org.springframework.validation.annotation.Validated;

/** Deployment configuration for V1.2 durable human approval TTL and expiration sweeping. */
@Component
@Validated
@ConfigurationProperties("agentflow.task.approval")
public class TaskApprovalProperties {
    @Min(1)
    @Max(86400)
    private int defaultTtlSeconds = 900;

    @Min(100)
    @Max(60000)
    private long expirationSweepIntervalMs = 5000;

    @Min(1)
    @Max(500)
    private int expirationSweepBatchSize = 50;

    public int getDefaultTtlSeconds() {
        return defaultTtlSeconds;
    }

    public void setDefaultTtlSeconds(int defaultTtlSeconds) {
        this.defaultTtlSeconds = defaultTtlSeconds;
    }

    public long getExpirationSweepIntervalMs() {
        return expirationSweepIntervalMs;
    }

    public void setExpirationSweepIntervalMs(long expirationSweepIntervalMs) {
        this.expirationSweepIntervalMs = expirationSweepIntervalMs;
    }

    public int getExpirationSweepBatchSize() {
        return expirationSweepBatchSize;
    }

    public void setExpirationSweepBatchSize(int expirationSweepBatchSize) {
        this.expirationSweepBatchSize = expirationSweepBatchSize;
    }
}
