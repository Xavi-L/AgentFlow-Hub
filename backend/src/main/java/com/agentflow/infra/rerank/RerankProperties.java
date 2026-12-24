package com.agentflow.infra.rerank;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.validation.annotation.Validated;

/** Optional deployment configuration for HTTP rerank and bounded RRF candidate pool. */
@Validated
@ConfigurationProperties("agentflow.rag")
public class RerankProperties {
    @Min(1)
    @Max(50)
    private int rrfTopM = 20;

    private Rerank rerank = new Rerank();

    public int getRrfTopM() {
        return rrfTopM;
    }

    public void setRrfTopM(int rrfTopM) {
        this.rrfTopM = rrfTopM;
    }

    public Rerank getRerank() {
        return rerank;
    }

    public void setRerank(Rerank rerank) {
        this.rerank = rerank == null ? new Rerank() : rerank;
    }

    public static class Rerank {
        private boolean enabled;
        private String baseUrl = "";
        private String apiKey = "";
        private String model = "";
        private String path = "/rerank";
        private Duration timeout = Duration.ofSeconds(10);
        @Min(1)
        @Max(50)
        private int maxCandidates = 20;

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public String getBaseUrl() {
            return baseUrl;
        }

        public void setBaseUrl(String baseUrl) {
            this.baseUrl = baseUrl == null ? "" : baseUrl;
        }

        public String getApiKey() {
            return apiKey;
        }

        public void setApiKey(String apiKey) {
            this.apiKey = apiKey == null ? "" : apiKey;
        }

        public String getModel() {
            return model;
        }

        public void setModel(String model) {
            this.model = model == null ? "" : model;
        }

        public String getPath() {
            return path;
        }

        public void setPath(String path) {
            this.path = path == null || path.isBlank() ? "/rerank" : path.trim();
        }

        public Duration getTimeout() {
            return timeout;
        }

        public void setTimeout(Duration timeout) {
            this.timeout = timeout == null ? Duration.ofSeconds(10) : timeout;
        }

        public int getMaxCandidates() {
            return maxCandidates;
        }

        public void setMaxCandidates(int maxCandidates) {
            this.maxCandidates = maxCandidates;
        }

        public boolean isReady() {
            return enabled
                    && baseUrl != null && !baseUrl.isBlank()
                    && model != null && !model.isBlank();
        }
    }
}
