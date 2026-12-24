package com.agentflow.agent.settings;

import com.agentflow.agent.rag.RetrievalMode;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/** Public, credential-free configuration defaults and capabilities for one selected model. */
public record AgentExecutionOptionsResponse(
        String policyVersion,
        String modelName,
        Defaults defaults,
        Limits limits,
        Capabilities capabilities
) {
    public record Defaults(
            int decisionMaxOutputTokens,
            @JsonInclude(JsonInclude.Include.ALWAYS) Integer finalMaxOutputTokens,
            String decisionResponseFormat,
            String thinkingMode,
            int modelCallTimeoutSeconds,
            String decisionProtocolMode,
            String retrievalMode,
            boolean finalStreamingEnabled,
            boolean decisionRepairEnabled
    ) {
        public Defaults(
                int decisionMaxOutputTokens,
                Integer finalMaxOutputTokens,
                String decisionResponseFormat,
                String thinkingMode,
                int modelCallTimeoutSeconds
        ) {
            this(decisionMaxOutputTokens, finalMaxOutputTokens, decisionResponseFormat,
                    thinkingMode, modelCallTimeoutSeconds, AgentExecutionSettingsPolicy.STRICT_JSON,
                    RetrievalMode.VECTOR_ONLY.name(), false, false);
        }

        public Defaults(
                int decisionMaxOutputTokens,
                Integer finalMaxOutputTokens,
                String decisionResponseFormat,
                String thinkingMode,
                int modelCallTimeoutSeconds,
                String decisionProtocolMode
        ) {
            this(decisionMaxOutputTokens, finalMaxOutputTokens, decisionResponseFormat,
                    thinkingMode, modelCallTimeoutSeconds, decisionProtocolMode,
                    RetrievalMode.VECTOR_ONLY.name(), false, false);
        }

        public Defaults(
                int decisionMaxOutputTokens,
                Integer finalMaxOutputTokens,
                String decisionResponseFormat,
                String thinkingMode,
                int modelCallTimeoutSeconds,
                String decisionProtocolMode,
                String retrievalMode
        ) {
            this(decisionMaxOutputTokens, finalMaxOutputTokens, decisionResponseFormat,
                    thinkingMode, modelCallTimeoutSeconds, decisionProtocolMode, retrievalMode, false, false);
        }

        public Defaults(
                int decisionMaxOutputTokens,
                Integer finalMaxOutputTokens,
                String decisionResponseFormat,
                String thinkingMode,
                int modelCallTimeoutSeconds,
                String decisionProtocolMode,
                String retrievalMode,
                boolean finalStreamingEnabled
        ) {
            this(decisionMaxOutputTokens, finalMaxOutputTokens, decisionResponseFormat,
                    thinkingMode, modelCallTimeoutSeconds, decisionProtocolMode, retrievalMode,
                    finalStreamingEnabled, false);
        }
    }

    public record Limits(int maxOutputTokens, int maxModelCallTimeoutSeconds) { }

    public record Capabilities(
            boolean jsonObject,
            boolean jsonSchema,
            boolean disableThinking,
            boolean nativeToolCalling,
            List<String> supportedRetrievalModes,
            boolean streamingSupported
    ) {
        public Capabilities {
            supportedRetrievalModes = supportedRetrievalModes == null
                    ? List.of(RetrievalMode.VECTOR_ONLY.name(), RetrievalMode.HYBRID_RRF.name())
                    : List.copyOf(supportedRetrievalModes);
        }

        public Capabilities(boolean jsonObject, boolean jsonSchema, boolean disableThinking) {
            this(jsonObject, jsonSchema, disableThinking, false,
                    List.of(RetrievalMode.VECTOR_ONLY.name(), RetrievalMode.HYBRID_RRF.name()), true);
        }

        public Capabilities(
                boolean jsonObject,
                boolean jsonSchema,
                boolean disableThinking,
                boolean nativeToolCalling
        ) {
            this(jsonObject, jsonSchema, disableThinking, nativeToolCalling,
                    List.of(RetrievalMode.VECTOR_ONLY.name(), RetrievalMode.HYBRID_RRF.name()), true);
        }

        public Capabilities(
                boolean jsonObject,
                boolean jsonSchema,
                boolean disableThinking,
                boolean nativeToolCalling,
                List<String> supportedRetrievalModes
        ) {
            this(jsonObject, jsonSchema, disableThinking, nativeToolCalling, supportedRetrievalModes, true);
        }
    }
}
