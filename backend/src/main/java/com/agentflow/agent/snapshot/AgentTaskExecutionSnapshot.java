package com.agentflow.agent.snapshot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.agentflow.agent.settings.ResolvedAgentExecutionSettings;
import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;

/** Immutable V0.1 execution dependency snapshot resolved before a future task dispatch. */
public record AgentTaskExecutionSnapshot(
        String snapshotVersion,
        AgentSnapshot agent,
        RuntimeSnapshot runtime,
        ChatModelSnapshot chatModel,
        RetrievalSnapshot retrieval,
        List<ToolSnapshot> tools,
        @JsonInclude(JsonInclude.Include.NON_NULL) ResolvedAgentExecutionSettings executionSettings,
        @JsonInclude(JsonInclude.Include.NON_NULL) ConversationContextSnapshot conversationContext
) {
    /** Historical v1 snapshots had no per-Agent execution settings. Never invent their past values. */
    public AgentTaskExecutionSnapshot(String snapshotVersion, AgentSnapshot agent, RuntimeSnapshot runtime,
            ChatModelSnapshot chatModel, RetrievalSnapshot retrieval, List<ToolSnapshot> tools) {
        this(snapshotVersion, agent, runtime, chatModel, retrieval, tools, null, null);
    }

    public AgentTaskExecutionSnapshot(String snapshotVersion, AgentSnapshot agent, RuntimeSnapshot runtime,
            ChatModelSnapshot chatModel, RetrievalSnapshot retrieval, List<ToolSnapshot> tools,
            ResolvedAgentExecutionSettings executionSettings) {
        this(snapshotVersion, agent, runtime, chatModel, retrieval, tools, executionSettings, null);
    }

    public AgentTaskExecutionSnapshot {
        requireText(snapshotVersion, "snapshotVersion");
        Objects.requireNonNull(agent, "agent must not be null");
        Objects.requireNonNull(runtime, "runtime must not be null");
        Objects.requireNonNull(chatModel, "chatModel must not be null");
        Objects.requireNonNull(retrieval, "retrieval must not be null");
        tools = List.copyOf(tools);
    }

    public AgentTaskExecutionSnapshot withConversationContext(ConversationContextSnapshot context) {
        return new AgentTaskExecutionSnapshot(
                snapshotVersion,
                agent,
                runtime,
                chatModel,
                retrieval,
                tools,
                executionSettings,
                context
        );
    }

    public record AgentSnapshot(
            String agentId,
            String systemPrompt,
            String status,
            int maxDecisionTurns,
            int maxToolCalls,
            int maxTotalTokens,
            int timeoutSeconds
    ) {
    }

    public record RuntimeSnapshot(
            String decisionProtocolVersion,
            String promptRulesVersion,
            String applicationRevision
    ) {
    }

    public record ChatModelSnapshot(
            String profileCode,
            String provider,
            String model,
            BigDecimal temperature,
            BigDecimal topP,
            int contextWindow,
            boolean supportsUsage
    ) {
    }

    public record RetrievalSnapshot(
            List<KnowledgeBaseSnapshot> knowledgeBases,
            int topK,
            BigDecimal similarityThreshold,
            boolean useRerank,
            @JsonInclude(JsonInclude.Include.NON_NULL) String retrievalMode
    ) {
        /** Historical snapshots before V1.3-A had no retrievalMode field and default to VECTOR_ONLY. */
        public RetrievalSnapshot(
                List<KnowledgeBaseSnapshot> knowledgeBases,
                int topK,
                BigDecimal similarityThreshold,
                boolean useRerank
        ) {
            this(knowledgeBases, topK, similarityThreshold, useRerank, null);
        }

        public RetrievalSnapshot {
            knowledgeBases = List.copyOf(knowledgeBases);
        }

        public String effectiveRetrievalMode() {
            return retrievalMode == null || retrievalMode.isBlank()
                    ? com.agentflow.agent.rag.RetrievalMode.VECTOR_ONLY.name()
                    : retrievalMode;
        }
    }

    public record KnowledgeBaseSnapshot(
            String knowledgeBaseId,
            String embeddingProfileCode,
            String chunkStrategyVersion,
            List<DocumentGenerationSnapshot> documents
    ) {
        public KnowledgeBaseSnapshot {
            documents = List.copyOf(documents);
        }
    }

    public record DocumentGenerationSnapshot(String documentId, long vectorGeneration) {
    }

    public record ToolSnapshot(
            String toolId,
            String toolCode,
            String name,
            String description,
            JsonNode inputSchema,
            String inputSchemaHash,
            String implementationVersion,
            int timeoutMs,
            @JsonInclude(JsonInclude.Include.NON_NULL) String toolType,
            @JsonInclude(JsonInclude.Include.NON_NULL) String mcpServerId,
            @JsonInclude(JsonInclude.Include.NON_NULL) String mcpServerCode,
            @JsonInclude(JsonInclude.Include.NON_NULL) String sideEffectClass,
            @JsonInclude(JsonInclude.Include.NON_NULL) Boolean requiresConfirmation,
            @JsonInclude(JsonInclude.Include.NON_NULL) String permissionLevel
    ) {
        public ToolSnapshot {
            if (inputSchema == null || !inputSchema.isObject()) {
                throw new IllegalArgumentException("inputSchema must be an object");
            }
            inputSchema = inputSchema.deepCopy();
        }

        public ToolSnapshot(
                String toolId,
                String toolCode,
                String name,
                String description,
                JsonNode inputSchema,
                String inputSchemaHash,
                String implementationVersion,
                int timeoutMs
        ) {
            this(toolId, toolCode, name, description, inputSchema, inputSchemaHash,
                    implementationVersion, timeoutMs, null, null, null, null, null, null);
        }

        public ToolSnapshot(
                String toolId,
                String toolCode,
                String name,
                String description,
                JsonNode inputSchema,
                String inputSchemaHash,
                String implementationVersion,
                int timeoutMs,
                String toolType,
                String mcpServerId,
                String mcpServerCode
        ) {
            this(toolId, toolCode, name, description, inputSchema, inputSchemaHash,
                    implementationVersion, timeoutMs, toolType, mcpServerId, mcpServerCode,
                    null, null, null);
        }

        public String effectiveToolType() {
            return toolType == null || toolType.isBlank() ? "BUILTIN" : toolType;
        }

        public String effectiveSideEffectClass() {
            return sideEffectClass == null || sideEffectClass.isBlank() ? "READ_ONLY" : sideEffectClass;
        }

        public boolean effectiveRequiresConfirmation() {
            return Boolean.TRUE.equals(requiresConfirmation);
        }

        public String effectivePermissionLevel() {
            return permissionLevel == null || permissionLevel.isBlank() ? "MEDIUM" : permissionLevel;
        }

        @Override
        public JsonNode inputSchema() {
            return inputSchema.deepCopy();
        }
    }

    public record ConversationContextSnapshot(
            String conversationId,
            int turnIndex,
            String windowPolicyVersion,
            int maxHistoryTurns,
            int maxHistoryTokens,
            int omittedTurnCount,
            List<ConversationTurnSnapshot> historyTurns
    ) {
        public ConversationContextSnapshot {
            requireText(conversationId, "conversationId");
            if (turnIndex < 1) {
                throw new IllegalArgumentException("turnIndex must be >= 1");
            }
            requireText(windowPolicyVersion, "windowPolicyVersion");
            if (maxHistoryTurns < 1) {
                throw new IllegalArgumentException("maxHistoryTurns must be >= 1");
            }
            if (maxHistoryTokens < 1) {
                throw new IllegalArgumentException("maxHistoryTokens must be >= 1");
            }
            if (omittedTurnCount < 0) {
                throw new IllegalArgumentException("omittedTurnCount must be >= 0");
            }
            historyTurns = List.copyOf(Objects.requireNonNull(historyTurns, "historyTurns must not be null"));
        }
    }

    public record ConversationTurnSnapshot(
            String taskId,
            int turnIndex,
            String userInput,
            String finalAnswer
    ) {
        public ConversationTurnSnapshot {
            requireText(taskId, "taskId");
            if (turnIndex < 1) {
                throw new IllegalArgumentException("turnIndex must be >= 1");
            }
            requireText(userInput, "userInput");
            requireText(finalAnswer, "finalAnswer");
        }
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
    }
}
