package com.agentflow.agent.snapshot;

import static com.agentflow.agent.AgentKnowledgeLimits.MAX_KNOWLEDGE_BINDINGS;

import com.agentflow.agent.binding.model.BoundKnowledgeBaseRow;
import com.agentflow.agent.configversion.AgentConfiguration;
import com.agentflow.agent.binding.model.BoundToolDefinitionRow;
import com.agentflow.agent.binding.model.ReadyDocumentGenerationRow;
import com.agentflow.agent.binding.repository.AgentKnowledgeBindingMapper;
import com.agentflow.agent.binding.repository.AgentToolBindingMapper;
import com.agentflow.agent.engine.TaskPromptBuilder;
import com.agentflow.agent.model.AgentApp;
import com.agentflow.agent.repository.AgentAppMapper;
import com.agentflow.agent.settings.AgentExecutionSettingsPolicy;
import com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot.AgentSnapshot;
import com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot.ChatModelSnapshot;
import com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot.DocumentGenerationSnapshot;
import com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot.KnowledgeBaseSnapshot;
import com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot.RetrievalSnapshot;
import com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot.RuntimeSnapshot;
import com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot.ToolSnapshot;
import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.knowledge.readiness.KnowledgeReadConfiguration;
import com.agentflow.tool.ToolSideEffectClass;
import com.agentflow.tool.adapter.mcp.McpToolSchemaValidator;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Resolves the M4B Agent, model, retrieval corpus, and tool dependencies under one short,
 * repeatable-read database transaction. No LLM, Qdrant, or tool I/O occurs here.
 */
@Service
public class AgentTaskSnapshotResolver {
    public static final String SNAPSHOT_VERSION = "agent-task-snapshot-v2";
    public static final String CHUNK_STRATEGY_VERSION = KnowledgeReadConfiguration.CHUNK_STRATEGY_VERSION;
    public static final String EMBEDDING_PROFILE_CODE = KnowledgeReadConfiguration.EMBEDDING_PROFILE_CODE;
    public static final String CHAT_PROFILE_CODE = "openai-compatible-default";
    private static final String IMPLEMENTATION_VERSION = "builtin-v1";
    private static final Map<String, String> ALLOWED_TOOL_HANDLERS = Map.of(
            "order_query", "orderQueryTool",
            "payment_log_query", "paymentLogQueryTool",
            "payment_issue_ticket_create", "paymentIssueTicketCreateTool"
    );

    private final AgentAppMapper agentAppMapper;
    private final AgentKnowledgeBindingMapper knowledgeBindingMapper;
    private final AgentToolBindingMapper toolBindingMapper;
    private final ObjectMapper objectMapper;
    private final String applicationRevision;
    private final AgentExecutionSettingsPolicy executionSettingsPolicy;
    private final McpToolSchemaValidator schemaValidator;

    public AgentTaskSnapshotResolver(
            AgentAppMapper agentAppMapper,
            AgentKnowledgeBindingMapper knowledgeBindingMapper,
            AgentToolBindingMapper toolBindingMapper,
            ObjectMapper objectMapper,
            String applicationRevision
    ) {
        this(agentAppMapper, knowledgeBindingMapper, toolBindingMapper, objectMapper,
                applicationRevision, AgentExecutionSettingsPolicy.defaults(),
                new McpToolSchemaValidator());
    }

    public AgentTaskSnapshotResolver(
            AgentAppMapper agentAppMapper,
            AgentKnowledgeBindingMapper knowledgeBindingMapper,
            AgentToolBindingMapper toolBindingMapper,
            ObjectMapper objectMapper,
            String applicationRevision,
            AgentExecutionSettingsPolicy executionSettingsPolicy
    ) {
        this(agentAppMapper, knowledgeBindingMapper, toolBindingMapper, objectMapper,
                applicationRevision, executionSettingsPolicy, new McpToolSchemaValidator());
    }

    @Autowired
    public AgentTaskSnapshotResolver(
            AgentAppMapper agentAppMapper,
            AgentKnowledgeBindingMapper knowledgeBindingMapper,
            AgentToolBindingMapper toolBindingMapper,
            ObjectMapper objectMapper,
            @Value("${agentflow.runtime.application-revision:development}") String applicationRevision,
            AgentExecutionSettingsPolicy executionSettingsPolicy,
            McpToolSchemaValidator schemaValidator
    ) {
        this.agentAppMapper = Objects.requireNonNull(agentAppMapper, "agentAppMapper must not be null");
        this.knowledgeBindingMapper = Objects.requireNonNull(
                knowledgeBindingMapper,
                "knowledgeBindingMapper must not be null"
        );
        this.toolBindingMapper = Objects.requireNonNull(toolBindingMapper, "toolBindingMapper must not be null");
        this.objectMapper = Objects.requireNonNull(objectMapper, "objectMapper must not be null");
        this.executionSettingsPolicy = Objects.requireNonNull(executionSettingsPolicy, "executionSettingsPolicy");
        this.schemaValidator = Objects.requireNonNull(schemaValidator, "schemaValidator must not be null");
        this.applicationRevision = applicationRevision == null || applicationRevision.isBlank()
                ? "development"
                : applicationRevision.trim();
    }

    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public AgentTaskExecutionSnapshot resolve(Long userId, Long agentId) {
        requirePositive(userId, "userId");
        requirePositive(agentId, "agentId");
        AgentApp agent = agentAppMapper.selectVisibleOwnedByIdForSnapshot(agentId, userId);
        if (agent == null) {
            throw new BusinessException(ErrorCode.COMMON_NOT_FOUND, "Agent not found");
        }
        if (!"ACTIVE".equals(agent.getStatus())) {
            throw new BusinessException(ErrorCode.AGENT_DISABLED, "Agent is disabled");
        }

        AgentSnapshot agentSnapshot = resolveAgent(agentId, agent);
        ChatModelSnapshot chatModel = resolveChatModel(agent);
        var resolvedSettings = executionSettingsPolicy.resolve(agent);
        RetrievalSnapshot retrieval = resolveRetrieval(userId, agentId, resolvedSettings.effectiveRetrievalMode());
        List<ToolSnapshot> tools = resolveTools(userId, agentId);
        return new AgentTaskExecutionSnapshot(
                SNAPSHOT_VERSION,
                agentSnapshot,
                new RuntimeSnapshot(
                        "agent-decision-json-v1",
                        TaskPromptBuilder.CURRENT_RULES_VERSION,
                        applicationRevision
                ),
                chatModel,
                retrieval,
                tools,
                resolvedSettings
        );
    }

    /** Frozen raw choices are resolved against today's owner, enabled Agent and dependency admission. */
    @Transactional(isolation = Isolation.REPEATABLE_READ)
    public AgentTaskExecutionSnapshot resolveConfiguration(Long userId, Long agentId, AgentConfiguration configuration) {
        requirePositive(userId, "userId");
        requirePositive(agentId, "agentId");
        AgentApp current = agentAppMapper.selectVisibleOwnedByIdForSnapshot(agentId, userId);
        if (current == null) throw new BusinessException(ErrorCode.COMMON_NOT_FOUND, "Agent not found");
        if (!"ACTIVE".equals(current.getStatus()))
            throw new BusinessException(ErrorCode.AGENT_DISABLED, "Agent is disabled");
        AgentApp agent = configuration.toExecutionAgent(agentId, current.getStatus());
        List<Long> knowledgeIds = configuration.orderedKnowledgeIds();
        requireKnowledgeBindingLimit(knowledgeIds.size());
        List<BoundKnowledgeBaseRow> knowledgeBases = knowledgeIds.isEmpty() ? List.of()
                : knowledgeBindingMapper.selectSelectedKnowledgeBases(userId, knowledgeIds);
        if (!java.util.Set.copyOf(knowledgeIds).equals(knowledgeBases.stream()
                .map(BoundKnowledgeBaseRow::getKnowledgeBaseId).collect(java.util.stream.Collectors.toSet())))
            throw invalidBinding("Knowledge base binding is invalid");
        Map<Long, BoundKnowledgeBaseRow> knowledgeById = new HashMap<>();
        knowledgeBases.forEach(row -> knowledgeById.put(row.getKnowledgeBaseId(), row));
        knowledgeBases = knowledgeIds.stream().map(knowledgeById::get).toList();
        List<ReadyDocumentGenerationRow> documents = knowledgeIds.isEmpty() ? List.of()
                : knowledgeBindingMapper.selectSelectedReadyDocumentGenerations(userId, knowledgeIds);
        List<Long> toolIds = configuration.orderedEnabledToolIds();
        if (configuration.toolBindings().size() > 20) throw invalidBinding("Too many tool bindings");
        List<BoundToolDefinitionRow> toolRows = toolIds.isEmpty() ? List.of()
                : toolBindingMapper.selectSelectedSnapshotTools(toolIds);
        if (!java.util.Set.copyOf(toolIds).equals(toolRows.stream().map(BoundToolDefinitionRow::getToolId)
                .collect(java.util.stream.Collectors.toSet()))) throw invalidBinding("Tool binding is invalid");
        Map<Long, BoundToolDefinitionRow> toolsById = new HashMap<>();
        toolRows.forEach(row -> toolsById.put(row.getToolId(), row));
        var resolvedSettings = executionSettingsPolicy.resolve(agent);
        return new AgentTaskExecutionSnapshot(SNAPSHOT_VERSION, resolveAgent(agentId, agent),
                new RuntimeSnapshot("agent-decision-json-v1", TaskPromptBuilder.CURRENT_RULES_VERSION, applicationRevision),
                resolveChatModel(agent),
                resolveRetrievalRows(knowledgeBases, documents, resolvedSettings.effectiveRetrievalMode()),
                toolIds.stream().map(toolsById::get).map(this::resolveTool).toList(), resolvedSettings);
    }

    public void validateConfigurationAgent(long agentId, AgentApp agent) {
        resolveAgent(agentId, agent);
        resolveChatModel(agent);
        executionSettingsPolicy.resolve(agent);
    }

    public void validateToolDefinitions(List<BoundToolDefinitionRow> tools) {
        tools.forEach(this::resolveTool);
    }

    private AgentSnapshot resolveAgent(Long agentId, AgentApp agent) {
        if (agent.getSystemPrompt() == null || agent.getSystemPrompt().isBlank()
                || agent.getMaxSteps() == null || agent.getMaxSteps() < 1
                || agent.getMaxToolCalls() == null || agent.getMaxToolCalls() < 0
                || agent.getMaxToolCalls() >= agent.getMaxSteps()
                || agent.getMaxTokens() == null || agent.getMaxTokens() < 256
                || agent.getTimeoutSeconds() == null || agent.getTimeoutSeconds() < 1) {
            throw invalidBinding("Agent execution configuration is invalid");
        }
        return new AgentSnapshot(
                String.valueOf(agentId),
                agent.getSystemPrompt(),
                agent.getStatus(),
                agent.getMaxSteps(),
                agent.getMaxToolCalls(),
                agent.getMaxTokens(),
                agent.getTimeoutSeconds()
        );
    }

    private ChatModelSnapshot resolveChatModel(AgentApp agent) {
        if (!"openai-compatible".equals(agent.getModelProvider())
                || agent.getModelName() == null || agent.getModelName().isBlank()
                || agent.getTemperature() == null || agent.getTopP() == null) {
            throw invalidBinding("Chat model profile is invalid");
        }
        return new ChatModelSnapshot(
                CHAT_PROFILE_CODE,
                agent.getModelProvider(),
                agent.getModelName(),
                agent.getTemperature(),
                agent.getTopP(),
                32_768,
                true
        );
    }

    private RetrievalSnapshot resolveRetrieval(Long userId, Long agentId, String retrievalMode) {
        // Keep legacy bindings readable for repair, but reject new tasks before any task/event/dispatch.
        requireKnowledgeBindingLimit(knowledgeBindingMapper.selectBoundKnowledgeBaseIds(agentId, userId).size());
        List<BoundKnowledgeBaseRow> knowledgeBases =
                knowledgeBindingMapper.selectActiveBoundKnowledgeBases(agentId, userId);
        requireKnowledgeBindingLimit(knowledgeBases.size());
        List<ReadyDocumentGenerationRow> readyDocuments =
                knowledgeBindingMapper.selectReadyDocumentGenerations(agentId, userId);
        return resolveRetrievalRows(knowledgeBases, readyDocuments, retrievalMode);
    }

    private RetrievalSnapshot resolveRetrievalRows(List<BoundKnowledgeBaseRow> knowledgeBases,
            List<ReadyDocumentGenerationRow> readyDocuments, String retrievalMode) {
        Map<Long, List<ReadyDocumentGenerationRow>> documentsByKnowledgeBase = new HashMap<>();
        for (ReadyDocumentGenerationRow document : readyDocuments) {
            if (!CHUNK_STRATEGY_VERSION.equals(document.getChunkStrategyVersion())) {
                throw invalidBinding("Knowledge chunk strategy is unsupported");
            }
            documentsByKnowledgeBase.computeIfAbsent(
                    document.getKnowledgeBaseId(),
                    ignored -> new ArrayList<>()
            ).add(document);
        }

        List<KnowledgeBaseSnapshot> snapshots = new ArrayList<>();
        int readyDocumentCount = 0;
        for (BoundKnowledgeBaseRow knowledgeBase : knowledgeBases) {
            requireFixedEmbeddingProfile(knowledgeBase);
            List<DocumentGenerationSnapshot> documents = documentsByKnowledgeBase
                    .getOrDefault(knowledgeBase.getKnowledgeBaseId(), List.of())
                    .stream()
                    .sorted(Comparator.comparing(ReadyDocumentGenerationRow::getDocumentId))
                    .map(document -> new DocumentGenerationSnapshot(
                            String.valueOf(document.getDocumentId()),
                            document.getVectorGeneration()
                    ))
                    .toList();
            readyDocumentCount += documents.size();
            snapshots.add(new KnowledgeBaseSnapshot(
                    String.valueOf(knowledgeBase.getKnowledgeBaseId()),
                    EMBEDDING_PROFILE_CODE,
                    CHUNK_STRATEGY_VERSION,
                    documents
            ));
        }
        if (readyDocumentCount == 0) {
            throw new BusinessException(
                    ErrorCode.RAG_KNOWLEDGE_NOT_READY,
                    "No bound knowledge document is ready for retrieval"
            );
        }
        boolean useRerank = com.agentflow.agent.rag.RetrievalMode.HYBRID_RRF_RERANK.name().equals(retrievalMode);
        return new RetrievalSnapshot(snapshots, 5, new BigDecimal("0.2"), useRerank, retrievalMode);
    }

    private List<ToolSnapshot> resolveTools(Long userId, Long agentId) {
        return toolBindingMapper.selectSnapshotTools(agentId, userId).stream()
                .map(this::resolveTool)
                .toList();
    }

    private ToolSnapshot resolveTool(BoundToolDefinitionRow row) {
        try {
            JsonNode inputSchema = objectMapper.readTree(row.getInputSchemaJson());
            JsonNode config = objectMapper.readTree(row.getConfigJson());
            String type = row.getType() == null || row.getType().isBlank()
                    ? "BUILTIN"
                    : row.getType();
            if ("BUILTIN".equals(type)) {
                String expectedHandler = ALLOWED_TOOL_HANDLERS.get(row.getToolCode());
                String sideEffectClass = row.getSideEffectClass() == null || row.getSideEffectClass().isBlank()
                        ? ToolSideEffectClass.READ_ONLY.name()
                        : row.getSideEffectClass();
                boolean readonlyFlag = config != null && config.isObject() && config.path("readonly").asBoolean(false);
                boolean sideEffectConsistent = ToolSideEffectClass.READ_ONLY.name().equals(sideEffectClass)
                        ? readonlyFlag
                        : ToolSideEffectClass.IDEMPOTENT_WRITE.name().equals(sideEffectClass)
                        && !readonlyFlag
                        && Boolean.TRUE.equals(row.getRequiresConfirmation());
                if (expectedHandler == null
                        || config == null || !config.isObject()
                        || !expectedHandler.equals(config.path("handler").asText())
                        || !sideEffectConsistent
                        || inputSchema == null || !inputSchema.isObject()
                        || row.getTimeoutMs() == null || row.getTimeoutMs() <= 0) {
                    throw invalidBinding("Tool definition is invalid");
                }
                JsonNode configuredVersion = config.get("implementationVersion");
                if (configuredVersion != null
                        && (!configuredVersion.isTextual()
                        || !IMPLEMENTATION_VERSION.equals(configuredVersion.textValue()))) {
                    throw invalidBinding("Tool implementation version is unsupported");
                }
                String permissionLevel = row.getPermissionLevel() == null || row.getPermissionLevel().isBlank()
                        ? "MEDIUM"
                        : row.getPermissionLevel();
                return new ToolSnapshot(
                        String.valueOf(row.getToolId()),
                        row.getToolCode(),
                        row.getName(),
                        row.getDescription(),
                        inputSchema,
                        sha256CanonicalJson(inputSchema),
                        IMPLEMENTATION_VERSION,
                        row.getTimeoutMs(),
                        "BUILTIN",
                        null,
                        null,
                        sideEffectClass,
                        Boolean.TRUE.equals(row.getRequiresConfirmation()),
                        permissionLevel
                );
            }
            if ("MCP".equals(type)) {
                return resolveMcpTool(row, inputSchema, config);
            }
            throw invalidBinding("Tool type is unsupported");
        } catch (JsonProcessingException ex) {
            throw invalidBinding("Tool definition JSON is invalid");
        }
    }

    private ToolSnapshot resolveMcpTool(
            BoundToolDefinitionRow row,
            JsonNode inputSchema,
            JsonNode config
    ) {
        String remoteToolName = text(config, "remoteToolName");
        String implementationVersion = text(config, "implementationVersion");
        if (row.getMcpServerId() == null || row.getMcpServerId() <= 0
                || row.getMcpServerCode() == null || row.getMcpServerCode().isBlank()
                || config == null || !config.isObject()
                || !config.path("readonly").asBoolean(false)
                || config.path("schemaDrifted").asBoolean(false)
                || config.path("remoteMissing").asBoolean(false)
                || remoteToolName == null || remoteToolName.isBlank()
                || implementationVersion == null || implementationVersion.isBlank()
                || (row.getRetryCount() != null && row.getRetryCount() != 0)
                || Boolean.TRUE.equals(row.getRequiresConfirmation())
                || inputSchema == null || !inputSchema.isObject()
                || row.getTimeoutMs() == null || row.getTimeoutMs() <= 0
                || schemaValidator.findViolation(inputSchema).isPresent()) {
            throw invalidBinding("Tool definition is invalid");
        }

        String schemaHash = sha256CanonicalJson(inputSchema);
        JsonNode remoteSchemaHash = config.get("remoteSchemaHash");
        if (remoteSchemaHash != null
                && (!remoteSchemaHash.isTextual()
                || !schemaHash.equals(remoteSchemaHash.textValue()))) {
            throw invalidBinding("Tool definition is invalid");
        }

        int timeoutMs = row.getTimeoutMs();
        if (row.getMcpServerTimeoutMs() != null && row.getMcpServerTimeoutMs() > 0) {
            timeoutMs = Math.min(timeoutMs, row.getMcpServerTimeoutMs());
        }
        String sideEffectClass = row.getSideEffectClass() == null || row.getSideEffectClass().isBlank()
                ? ToolSideEffectClass.READ_ONLY.name()
                : row.getSideEffectClass();
        String permissionLevel = row.getPermissionLevel() == null || row.getPermissionLevel().isBlank()
                ? "MEDIUM"
                : row.getPermissionLevel();
        return new ToolSnapshot(
                String.valueOf(row.getToolId()),
                row.getToolCode(),
                row.getName(),
                row.getDescription(),
                inputSchema,
                schemaHash,
                implementationVersion,
                timeoutMs,
                "MCP",
                String.valueOf(row.getMcpServerId()),
                row.getMcpServerCode(),
                sideEffectClass,
                Boolean.TRUE.equals(row.getRequiresConfirmation()),
                permissionLevel
        );
    }

    private static String text(JsonNode node, String field) {
        if (node == null) {
            return null;
        }
        JsonNode value = node.get(field);
        return value != null && value.isTextual() ? value.textValue() : null;
    }

    private static void requireFixedEmbeddingProfile(BoundKnowledgeBaseRow knowledgeBase) {
        if (KnowledgeReadConfiguration.embeddingProfileCode(
                knowledgeBase.getEmbeddingProvider(), knowledgeBase.getEmbeddingModel()) == null
                || KnowledgeReadConfiguration.chunkStrategyVersion(
                knowledgeBase.getChunkSize(), knowledgeBase.getChunkOverlap()) == null) {
            throw invalidBinding("Knowledge base embedding profile is unsupported");
        }
    }

    private String sha256CanonicalJson(JsonNode value) {
        try {
            String canonicalJson = objectMapper.writeValueAsString(canonicalize(value));
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(canonicalJson.getBytes(StandardCharsets.UTF_8)));
        } catch (JsonProcessingException | NoSuchAlgorithmException ex) {
            throw new IllegalStateException("Unable to hash tool schema", ex);
        }
    }

    private static JsonNode canonicalize(JsonNode value) {
        if (value.isObject()) {
            ObjectNode canonical = JsonNodeFactory.instance.objectNode();
            List<String> fields = new ArrayList<>();
            value.fieldNames().forEachRemaining(fields::add);
            fields.stream().sorted().forEach(field -> canonical.set(field, canonicalize(value.get(field))));
            return canonical;
        }
        if (value.isArray()) {
            ArrayNode canonical = JsonNodeFactory.instance.arrayNode();
            value.forEach(item -> canonical.add(canonicalize(item)));
            return canonical;
        }
        return value.deepCopy();
    }

    private static void requirePositive(Long value, String field) {
        if (value == null || value <= 0) {
            throw new BusinessException(ErrorCode.COMMON_PARAM_INVALID, field + " must be positive");
        }
    }

    private static void requireKnowledgeBindingLimit(int count) {
        if (count > MAX_KNOWLEDGE_BINDINGS) {
            throw invalidBinding("Agent supports at most " + MAX_KNOWLEDGE_BINDINGS
                    + " knowledge base bindings; remove excess bindings before creating a task");
        }
    }

    private static BusinessException invalidBinding(String message) {
        return new BusinessException(ErrorCode.AGENT_BINDING_INVALID, message);
    }
}
