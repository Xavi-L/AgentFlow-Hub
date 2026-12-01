package com.agentflow.agent.snapshot;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.agentflow.agent.binding.model.BoundKnowledgeBaseRow;
import com.agentflow.agent.binding.model.BoundToolDefinitionRow;
import com.agentflow.agent.binding.model.ReadyDocumentGenerationRow;
import com.agentflow.agent.binding.repository.AgentKnowledgeBindingMapper;
import com.agentflow.agent.binding.repository.AgentToolBindingMapper;
import com.agentflow.agent.configversion.AgentConfiguration;
import com.agentflow.agent.model.AgentApp;
import com.agentflow.agent.repository.AgentAppMapper;
import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.LongStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

@ExtendWith(MockitoExtension.class)
class AgentTaskSnapshotResolverTest {
    private static final String MCP_SCHEMA = """
            {"type":"object","properties":{"channel":{"type":"string","minLength":1,"maxLength":64}},
             "required":["channel"],"additionalProperties":false}
            """;
    private static final String MCP_CONFIG = """
            {"readonly":true,"remoteToolName":"payment_channel_status_query",
             "implementationVersion":"mcp-v1-abc","schemaDrifted":false,"remoteMissing":false,
             "endpointUrl":"https://internal.example/mcp",
             "secretRef":"agentflow.mcp.secrets.demo-token",
             "authType":"BEARER_TOKEN","authHeaderName":"Authorization"}
            """;
    @Mock
    private AgentAppMapper agentAppMapper;
    @Mock
    private AgentKnowledgeBindingMapper knowledgeBindingMapper;
    @Mock
    private AgentToolBindingMapper toolBindingMapper;

    private AgentTaskSnapshotResolver resolver;

    @BeforeEach
    void setUp() {
        resolver = new AgentTaskSnapshotResolver(
                agentAppMapper,
                knowledgeBindingMapper,
                toolBindingMapper,
                new ObjectMapper(),
                "de90d98"
        );
    }

    @Test
    void shouldResolveOneImmutableCanonicalExecutionSnapshot() {
        AgentApp agent = activeAgent();
        agent.setDecisionMaxOutputTokens(2048);
        agent.setFinalMaxOutputTokens(3000);
        agent.setModelCallTimeoutSeconds(120);
        BoundKnowledgeBaseRow knowledgeBase = knowledgeBase(201L);
        ReadyDocumentGenerationRow document = readyDocument(201L, 501L, 3L);
        BoundToolDefinitionRow tool = tool(
                270000000000000001L,
                "order_query",
                "{\"b\":1,\"a\":2}",
                "{\"handler\":\"orderQueryTool\",\"readonly\":true}"
        );
        when(agentAppMapper.selectVisibleOwnedByIdForSnapshot(301L, 101L)).thenReturn(agent);
        when(knowledgeBindingMapper.selectActiveBoundKnowledgeBases(301L, 101L))
                .thenReturn(List.of(knowledgeBase));
        when(knowledgeBindingMapper.selectReadyDocumentGenerations(301L, 101L))
                .thenReturn(List.of(document));
        when(toolBindingMapper.selectSnapshotTools(301L, 101L)).thenReturn(List.of(tool));

        AgentTaskExecutionSnapshot snapshot = resolver.resolve(101L, 301L);

        assertThat(snapshot.snapshotVersion()).isEqualTo("agent-task-snapshot-v2");
        assertThat(snapshot.runtime().promptRulesVersion()).isEqualTo("agent-runtime-rules-v2");
        assertThat(snapshot.executionSettings().decisionMaxOutputTokens()).isEqualTo(2048);
        assertThat(snapshot.executionSettings().finalMaxOutputTokens()).isEqualTo(3000);
        assertThat(snapshot.executionSettings().modelCallTimeoutSeconds()).isEqualTo(120);
        assertThat(snapshot.agent().agentId()).isEqualTo("301");
        assertThat(snapshot.agent().maxDecisionTurns()).isEqualTo(6);
        assertThat(snapshot.runtime().applicationRevision()).isEqualTo("de90d98");
        assertThat(snapshot.chatModel().profileCode()).isEqualTo("openai-compatible-default");
        assertThat(snapshot.retrieval().knowledgeBases()).singleElement().satisfies(kb -> {
            assertThat(kb.knowledgeBaseId()).isEqualTo("201");
            assertThat(kb.embeddingProfileCode()).isEqualTo("dashscope-te-v4-1024-cosine");
            assertThat(kb.chunkStrategyVersion()).isEqualTo("structured-token-v1");
            assertThat(kb.documents()).containsExactly(
                    new AgentTaskExecutionSnapshot.DocumentGenerationSnapshot("501", 3L)
            );
        });
        assertThat(snapshot.tools()).singleElement().satisfies(resolvedTool -> {
            assertThat(resolvedTool.toolCode()).isEqualTo("order_query");
            assertThat(resolvedTool.implementationVersion()).isEqualTo("builtin-v1");
            assertThat(resolvedTool.inputSchemaHash()).isEqualTo(
                    "d3626ac30a87e6f7a6428233b3c68299976865fa5508e4267c5415c76af7a772"
            );
            ((ObjectNode) resolvedTool.inputSchema()).put("mutated", true);
            assertThat(resolvedTool.inputSchema().has("mutated")).isFalse();
        });

        agent.setSystemPrompt("changed later");
        agent.setDecisionMaxOutputTokens(512);
        assertThat(snapshot.executionSettings().decisionMaxOutputTokens()).isEqualTo(2048);
        knowledgeBase.setKnowledgeBaseId(999L);
        tool.setName("changed later");
        assertThat(snapshot.agent().systemPrompt()).isEqualTo("Diagnose payment failures.");
        assertThat(snapshot.retrieval().knowledgeBases().getFirst().knowledgeBaseId()).isEqualTo("201");
        assertThat(snapshot.tools().getFirst().name()).isEqualTo("Order Query");
        assertThatThrownBy(() -> snapshot.tools().add(snapshot.tools().getFirst()))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void shouldResolveMcpToolIntoSnapshotWithoutLeakingEndpointOrSecret() throws Exception {
        when(agentAppMapper.selectVisibleOwnedByIdForSnapshot(301L, 101L)).thenReturn(activeAgent());
        when(knowledgeBindingMapper.selectActiveBoundKnowledgeBases(301L, 101L))
                .thenReturn(List.of(knowledgeBase(201L)));
        when(knowledgeBindingMapper.selectReadyDocumentGenerations(301L, 101L))
                .thenReturn(List.of(readyDocument(201L, 501L, 3L)));
        when(toolBindingMapper.selectSnapshotTools(301L, 101L)).thenReturn(List.of(validMcpRow()));

        AgentTaskExecutionSnapshot snapshot = resolver.resolve(101L, 301L);

        assertThat(snapshot.tools()).singleElement().satisfies(tool -> {
            assertThat(tool.toolType()).isEqualTo("MCP");
            assertThat(tool.mcpServerId()).isEqualTo("9001");
            assertThat(tool.mcpServerCode()).isEqualTo("v10a-demo");
            assertThat(tool.implementationVersion()).isEqualTo("mcp-v1-abc");
            assertThat(tool.timeoutMs()).isEqualTo(5000);
            assertThat(tool.inputSchemaHash()).isEqualTo(sha256Canonical(MCP_SCHEMA));
        });

        String serialized = new ObjectMapper().writeValueAsString(snapshot);
        assertThat(serialized).contains(
                "\"toolType\":\"MCP\"",
                "\"mcpServerId\":\"9001\"",
                "\"mcpServerCode\":\"v10a-demo\""
        );
        assertThat(serialized).doesNotContain(
                "endpointUrl",
                "secretRef",
                "authHeaderName",
                "https://internal.example/mcp",
                "agentflow.mcp.secrets.demo-token"
        );
    }

    @Test
    void shouldRejectInvalidMcpToolRows() {
        BoundToolDefinitionRow drifted = validMcpRow();
        drifted.setConfigJson(MCP_CONFIG.replace("\"schemaDrifted\":false", "\"schemaDrifted\":true"));
        assertRejected(drifted, "drifted schema");

        BoundToolDefinitionRow remoteMissing = validMcpRow();
        remoteMissing.setConfigJson(MCP_CONFIG.replace("\"remoteMissing\":false", "\"remoteMissing\":true"));
        assertRejected(remoteMissing, "remote missing");

        BoundToolDefinitionRow notReadonly = validMcpRow();
        notReadonly.setConfigJson(MCP_CONFIG.replace("\"readonly\":true", "\"readonly\":false"));
        assertRejected(notReadonly, "readonly false");

        BoundToolDefinitionRow retried = validMcpRow();
        retried.setRetryCount(1);
        assertRejected(retried, "retry count");

        BoundToolDefinitionRow confirmation = validMcpRow();
        confirmation.setRequiresConfirmation(true);
        assertRejected(confirmation, "requires confirmation");

        BoundToolDefinitionRow numberSchema = validMcpRow();
        numberSchema.setInputSchemaJson("""
                {"type":"object","properties":{"channel":{"type":"number"}},"required":["channel"],
                 "additionalProperties":false}
                """);
        assertRejected(numberSchema, "unsupported number schema");

        BoundToolDefinitionRow refSchema = validMcpRow();
        refSchema.setInputSchemaJson("""
                {"type":"object","$ref":"#/definitions/channel","properties":{}}
                """);
        assertRejected(refSchema, "unsupported $ref schema");

        BoundToolDefinitionRow mismatchedHash = validMcpRow();
        mismatchedHash.setConfigJson("""
                {"readonly":true,"remoteToolName":"payment_channel_status_query",
                 "implementationVersion":"mcp-v1-abc","remoteSchemaHash":"deadbeef"}
                """);
        assertRejected(mismatchedHash, "mismatched remote schema hash");

        BoundToolDefinitionRow missingServerId = validMcpRow();
        missingServerId.setMcpServerId(null);
        assertRejected(missingServerId, "missing mcpServerId");

        BoundToolDefinitionRow missingServerCode = validMcpRow();
        missingServerCode.setMcpServerCode(null);
        assertRejected(missingServerCode, "missing mcpServerCode");
    }

    @Test
    void shouldResolveConfigurationWithMixedBuiltinAndMcpTools() {
        when(agentAppMapper.selectVisibleOwnedByIdForSnapshot(301L, 101L)).thenReturn(activeAgent());
        when(knowledgeBindingMapper.selectSelectedKnowledgeBases(101L, List.of(201L)))
                .thenReturn(List.of(knowledgeBase(201L)));
        when(knowledgeBindingMapper.selectSelectedReadyDocumentGenerations(101L, List.of(201L)))
                .thenReturn(List.of(readyDocument(201L, 501L, 3L)));
        BoundToolDefinitionRow builtin = tool(
                270000000000000001L,
                "order_query",
                "{\"b\":1,\"a\":2}",
                "{\"handler\":\"orderQueryTool\",\"readonly\":true}"
        );
        when(toolBindingMapper.selectSelectedSnapshotTools(
                List.of(270000000000000001L, 5001L)
        )).thenReturn(List.of(builtin, validMcpRow()));

        AgentConfiguration configuration = new AgentConfiguration(
                "Diagnose payment failures.",
                new AgentConfiguration.Model(
                        "openai-compatible", "qwen3", new BigDecimal("0.2"), new BigDecimal("0.8")),
                new AgentConfiguration.Budgets(6, 4, 8000, 120),
                new AgentConfiguration.Overrides(null, null, null, null, null),
                List.of(new AgentConfiguration.KnowledgeBinding("201", 0)),
                List.of(
                        new AgentConfiguration.ToolBinding("270000000000000001", true, 0),
                        new AgentConfiguration.ToolBinding("5001", true, 1)
                )
        );

        AgentTaskExecutionSnapshot snapshot = resolver.resolveConfiguration(101L, 301L, configuration);

        assertThat(snapshot.tools())
                .extracting(AgentTaskExecutionSnapshot.ToolSnapshot::toolType)
                .containsExactly("BUILTIN", "MCP");
        assertThat(snapshot.tools())
                .extracting(AgentTaskExecutionSnapshot.ToolSnapshot::toolCode)
                .containsExactly("order_query", "mcp__v10a-demo__payment_channel_status_query");
    }

    @Test
    void shouldFailBeforeTaskCreationWhenNoBoundDocumentIsReady() {
        when(agentAppMapper.selectVisibleOwnedByIdForSnapshot(301L, 101L)).thenReturn(activeAgent());
        when(knowledgeBindingMapper.selectActiveBoundKnowledgeBases(301L, 101L))
                .thenReturn(List.of(knowledgeBase(201L)));
        when(knowledgeBindingMapper.selectReadyDocumentGenerations(301L, 101L))
                .thenReturn(List.of());

        assertThatThrownBy(() -> resolver.resolve(101L, 301L))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.RAG_KNOWLEDGE_NOT_READY));
    }

    @Test
    void shouldFreezeAllTwentyBindingsWhenOneDocumentIsReady() {
        List<Long> ids = LongStream.range(201, 221).boxed().toList();
        when(agentAppMapper.selectVisibleOwnedByIdForSnapshot(301L, 101L)).thenReturn(activeAgent());
        when(knowledgeBindingMapper.selectBoundKnowledgeBaseIds(301L, 101L)).thenReturn(ids);
        when(knowledgeBindingMapper.selectActiveBoundKnowledgeBases(301L, 101L))
                .thenReturn(ids.stream().map(AgentTaskSnapshotResolverTest::knowledgeBase).toList());
        when(knowledgeBindingMapper.selectReadyDocumentGenerations(301L, 101L))
                .thenReturn(List.of(readyDocument(201L, 501L, 0L)));

        var snapshot = resolver.resolve(101L, 301L);

        assertThat(snapshot.retrieval().knowledgeBases()).hasSize(20)
                .extracting(AgentTaskExecutionSnapshot.KnowledgeBaseSnapshot::knowledgeBaseId)
                .containsExactlyElementsOf(ids.stream().map(String::valueOf).toList());
        assertThat(snapshot.retrieval().knowledgeBases().getFirst().documents()).hasSize(1);
        assertThat(snapshot.retrieval().knowledgeBases().stream().skip(1))
                .allSatisfy(kb -> assertThat(kb.documents()).isEmpty());
    }

    @Test
    void shouldRejectTwentyOnePersistedBindingsBeforeActiveOrReadyFiltering() {
        when(agentAppMapper.selectVisibleOwnedByIdForSnapshot(301L, 101L)).thenReturn(activeAgent());
        when(knowledgeBindingMapper.selectBoundKnowledgeBaseIds(301L, 101L))
                .thenReturn(LongStream.range(201, 222).boxed().toList());

        assertThatThrownBy(() -> resolver.resolve(101L, 301L))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.AGENT_BINDING_INVALID));

        verify(knowledgeBindingMapper, never()).selectActiveBoundKnowledgeBases(301L, 101L);
        verify(knowledgeBindingMapper, never()).selectReadyDocumentGenerations(301L, 101L);
        verifyNoInteractions(toolBindingMapper);
    }

    @Test
    void shouldDefensivelyRejectTwentyOneActiveBindingsBeforeReadyLookup() {
        when(agentAppMapper.selectVisibleOwnedByIdForSnapshot(301L, 101L)).thenReturn(activeAgent());
        when(knowledgeBindingMapper.selectBoundKnowledgeBaseIds(301L, 101L)).thenReturn(List.of(201L));
        when(knowledgeBindingMapper.selectActiveBoundKnowledgeBases(301L, 101L))
                .thenReturn(LongStream.range(201, 222).mapToObj(AgentTaskSnapshotResolverTest::knowledgeBase).toList());

        assertThatThrownBy(() -> resolver.resolve(101L, 301L))
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.AGENT_BINDING_INVALID));

        verify(knowledgeBindingMapper, never()).selectReadyDocumentGenerations(301L, 101L);
        verifyNoInteractions(toolBindingMapper);
    }

    @Test
    void shouldRejectDisabledAgentBeforeReadingBindings() {
        AgentApp agent = activeAgent();
        agent.setStatus("DISABLED");
        when(agentAppMapper.selectVisibleOwnedByIdForSnapshot(301L, 101L)).thenReturn(agent);

        assertThatThrownBy(() -> resolver.resolve(101L, 301L))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.AGENT_DISABLED));
    }

    @Test
    void shouldRejectAnIncompatibleEmbeddingProfile() {
        BoundKnowledgeBaseRow knowledgeBase = knowledgeBase(201L);
        knowledgeBase.setEmbeddingModel("text-embedding-v3");
        when(agentAppMapper.selectVisibleOwnedByIdForSnapshot(301L, 101L)).thenReturn(activeAgent());
        when(knowledgeBindingMapper.selectActiveBoundKnowledgeBases(301L, 101L))
                .thenReturn(List.of(knowledgeBase));
        when(knowledgeBindingMapper.selectReadyDocumentGenerations(301L, 101L))
                .thenReturn(List.of(readyDocument(201L, 501L, 0L)));

        assertThatThrownBy(() -> resolver.resolve(101L, 301L))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.AGENT_BINDING_INVALID));
    }

    @Test
    void shouldKeepRejectingNoncanonicalChunkConfiguration() {
        BoundKnowledgeBaseRow knowledgeBase = knowledgeBase(201L);
        knowledgeBase.setChunkSize(400);
        when(agentAppMapper.selectVisibleOwnedByIdForSnapshot(301L, 101L)).thenReturn(activeAgent());
        when(knowledgeBindingMapper.selectActiveBoundKnowledgeBases(301L, 101L))
                .thenReturn(List.of(knowledgeBase));
        when(knowledgeBindingMapper.selectReadyDocumentGenerations(301L, 101L))
                .thenReturn(List.of(readyDocument(201L, 501L, 0L)));

        assertThatThrownBy(() -> resolver.resolve(101L, 301L))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(ErrorCode.AGENT_BINDING_INVALID));
    }

    @Test
    void shouldUseRepeatableReadForTheDatabaseOnlySnapshotBoundary() throws Exception {
        Transactional transactional = AgentTaskSnapshotResolver.class
                .getMethod("resolve", Long.class, Long.class)
                .getAnnotation(Transactional.class);

        assertThat(transactional).isNotNull();
        assertThat(transactional.isolation()).isEqualTo(Isolation.REPEATABLE_READ);
    }

    private static AgentApp activeAgent() {
        AgentApp agent = new AgentApp();
        agent.setId(301L);
        agent.setSystemPrompt("Diagnose payment failures.");
        agent.setModelProvider("openai-compatible");
        agent.setModelName("qwen3");
        agent.setTemperature(new BigDecimal("0.2"));
        agent.setTopP(new BigDecimal("0.8"));
        agent.setMaxSteps(6);
        agent.setMaxToolCalls(4);
        agent.setMaxTokens(8000);
        agent.setTimeoutSeconds(120);
        agent.setStatus("ACTIVE");
        return agent;
    }

    private static BoundKnowledgeBaseRow knowledgeBase(long id) {
        BoundKnowledgeBaseRow row = new BoundKnowledgeBaseRow();
        row.setKnowledgeBaseId(id);
        row.setEmbeddingProvider("dashscope");
        row.setEmbeddingModel("text-embedding-v4");
        row.setChunkSize(800);
        row.setChunkOverlap(120);
        return row;
    }

    private static ReadyDocumentGenerationRow readyDocument(long kbId, long documentId, long generation) {
        ReadyDocumentGenerationRow row = new ReadyDocumentGenerationRow();
        row.setKnowledgeBaseId(kbId);
        row.setDocumentId(documentId);
        row.setVectorGeneration(generation);
        row.setChunkStrategyVersion("structured-token-v1");
        return row;
    }

    private static BoundToolDefinitionRow tool(long id, String code, String schema, String config) {
        BoundToolDefinitionRow row = new BoundToolDefinitionRow();
        row.setToolId(id);
        row.setToolCode(code);
        row.setName("Order Query");
        row.setDescription("Read an order");
        row.setInputSchemaJson(schema);
        row.setConfigJson(config);
        row.setTimeoutMs(3000);
        return row;
    }

    private static BoundToolDefinitionRow validMcpRow() {
        BoundToolDefinitionRow row = new BoundToolDefinitionRow();
        row.setToolId(5001L);
        row.setToolCode("mcp__v10a-demo__payment_channel_status_query");
        row.setName("Payment Channel Status Query");
        row.setDescription("Query the status of a payment channel.");
        row.setInputSchemaJson(MCP_SCHEMA);
        row.setConfigJson(MCP_CONFIG);
        row.setTimeoutMs(8000);
        row.setType("MCP");
        row.setMcpServerId(9001L);
        row.setMcpServerCode("v10a-demo");
        row.setMcpServerTimeoutMs(5000);
        row.setRetryCount(0);
        row.setRequiresConfirmation(false);
        return row;
    }

    private void assertRejected(BoundToolDefinitionRow row, String description) {
        assertThatThrownBy(() -> resolver.validateToolDefinitions(List.of(row)))
                .as(description)
                .isInstanceOfSatisfying(BusinessException.class,
                        failure -> assertThat(failure.getErrorCode()).isEqualTo(ErrorCode.AGENT_BINDING_INVALID));
    }

    private static String sha256Canonical(String json) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        JsonNode canonical = canonicalize(mapper.readTree(json));
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(
                digest.digest(mapper.writeValueAsString(canonical).getBytes(StandardCharsets.UTF_8))
        );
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
}
