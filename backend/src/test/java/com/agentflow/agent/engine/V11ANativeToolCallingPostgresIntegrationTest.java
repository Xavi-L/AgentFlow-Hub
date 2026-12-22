package com.agentflow.agent.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

import com.agentflow.agent.configversion.ConfigCanonicalJson;
import com.agentflow.agent.task.dispatch.TaskDispatcher;
import com.agentflow.agent.task.execution.TaskRunner;
import com.agentflow.infra.llm.LlmChatRequest;
import com.agentflow.infra.llm.LlmChatResult;
import com.agentflow.infra.llm.LlmGateway;
import com.agentflow.infra.llm.LlmTokenUsage;
import com.agentflow.infra.llm.LlmToolCall;
import com.agentflow.infra.llm.LlmToolChatRequest;
import com.agentflow.infra.llm.LlmToolChatResult;
import com.agentflow.knowledge.vector.ChunkVectorIdentityFactory;
import com.agentflow.knowledge.vector.EmbeddingGateway;
import com.agentflow.knowledge.vector.EmbeddingVector;
import com.agentflow.knowledge.vector.VectorSearchHit;
import com.agentflow.knowledge.vector.VectorStoreGateway;
import com.agentflow.user.model.AppUser;
import com.agentflow.user.security.JwtService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Real disposable PostgreSQL 18 + real loopback demo-mcp-server integration tests for V1.1-A. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@EnabledIfSystemProperty(named = "agentflow.postgres.integration", matches = "true")
class V11ANativeToolCallingPostgresIntegrationTest {

    static final long ADMIN_ID = 8501L;
    static final long USER_ID = 8502L;
    static final long KB_ID = 8504L;
    static final long DOC_ID = 8505L;
    static final long CHUNK_ID = 8506L;
    static final long ORDER_TOOL = 270000000000000001L;
    static final long PAYMENT_TOOL = 280000000000000001L;
    static final String VERIFIED_MODEL = "v11a-native-model";
    static final String UNVERIFIED_MODEL = "v11a-unverified-model";
    static final String SECRET = "v11a-demo-mcp-secret";
    static final String SECRET_REF = "agentflow.mcp.secrets.v11a-demo";
    static final String CHUNK_CONTENT =
            "Payment channel timeout diagnosis requires inspecting order_query and payment_channel_status_query.";
    static final String VECTOR_ID = "85000000-0000-0000-0000-000000000006";

    static final HttpClient DEMO_HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
    static volatile Process demoProcess;
    static volatile int demoPort;

    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtService jwt;
    @Autowired ObjectMapper json;
    @Autowired TaskRunner runner;

    @MockBean TaskDispatcher dispatcher;
    @MockBean LlmGateway llm;
    @MockBean EmbeddingGateway embeddings;
    @MockBean VectorStoreGateway vectors;

    String adminToken;
    String userToken;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> System.getProperty("agentflow.postgres.url"));
        registry.add("spring.datasource.username", () -> System.getProperty("agentflow.postgres.user"));
        registry.add("spring.datasource.password", () -> System.getProperty("agentflow.postgres.password", ""));
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "12");
        registry.add("agentflow.security.jwt.secret-base64", () -> "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=");
        registry.add("agentflow.task.execution.mode", () -> "engine");
        registry.add("agentflow.agent.execution-policy.native-tool-calling-models", () -> VERIFIED_MODEL);
        registry.add("agentflow.agent.execution-policy.json-object-models", () -> VERIFIED_MODEL);
        registry.add("agentflow.mcp.require-https", () -> "true");
        registry.add("agentflow.mcp.allow-loopback-for-local", () -> "true");
        registry.add("agentflow.mcp.allowed-hosts", () -> "127.0.0.1:" + demoPort);
        registry.add("agentflow.mcp.secrets.v11a-demo", () -> SECRET);
        registry.add("mybatis-plus.configuration.log-impl", () -> "org.apache.ibatis.logging.nologging.NoLoggingImpl");
        registry.add("logging.level.com.agentflow", () -> "WARN");
    }

    @BeforeAll
    static void startDemoServer() throws Exception {
        Path script = resolveRepoRoot().resolve("demo-mcp-server/server.py");
        assertThat(Files.isRegularFile(script)).isTrue();
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            demoPort = socket.getLocalPort();
        }
        ProcessBuilder pb = new ProcessBuilder(
                "python3", script.toAbsolutePath().toString(),
                "--host", "127.0.0.1",
                "--port", String.valueOf(demoPort),
                "--bearer-token", SECRET
        );
        pb.redirectErrorStream(true);
        pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        demoProcess = pb.start();
        waitForDemoHealth();
    }

    @AfterAll
    static void stopDemoServer() {
        if (demoProcess != null) {
            demoProcess.destroyForcibly();
            demoProcess = null;
        }
    }

    @BeforeEach
    void resetDatabase() {
        jdbc.execute("""
                TRUNCATE TABLE rag_retrieval_hit, rag_retrieval_log, llm_call_log, tool_call_log,
                    agent_step, agent_task_event, agent_task, agent_config_version,
                    agent_knowledge_binding, agent_tool_binding, agent_app,
                    knowledge_chunk, knowledge_document, knowledge_base
                CASCADE
                """);
        jdbc.update("DELETE FROM tool_definition WHERE type = 'MCP'");
        jdbc.update("DELETE FROM mcp_server");
        jdbc.update("DELETE FROM app_user WHERE id IN (?, ?)", ADMIN_ID, USER_ID);
        jdbc.update("""
                INSERT INTO app_user (id, username, email, password_hash, display_name, role, status, created_at, updated_at)
                VALUES (?, 'v11a_admin', 'v11a_admin@test.local', 'hash', 'V11A Admin', 'ADMIN', 'ACTIVE', now(), now()),
                       (?, 'v11a_user', 'v11a_user@test.local', 'hash', 'V11A User', 'USER', 'ACTIVE', now(), now())
                """, ADMIN_ID, USER_ID);
        jdbc.update("""
                INSERT INTO knowledge_base (id, user_id, name)
                VALUES (?, ?, 'Payment KB')
                """, KB_ID, USER_ID);
        jdbc.update("""
                INSERT INTO knowledge_document (id, user_id, knowledge_base_id, file_name, file_type,
                    mime_type, file_size, storage_bucket, storage_object_key, parse_status, vector_generation)
                VALUES (?, ?, ?, 'guide.md', 'MD', 'text/markdown', 100, 'test', 'v11a-guide', 'COMPLETED', 1)
                """, DOC_ID, USER_ID, KB_ID);
        jdbc.update("""
                INSERT INTO knowledge_chunk (id, user_id, knowledge_base_id, document_id, chunk_index,
                    content, char_count, token_count, vectorization_status, content_hash, vector_id,
                    vector_generation, chunk_strategy_version)
                VALUES (?, ?, ?, ?, 0, ?, ?, 12, 'COMPLETED', ?, ?, 1, 'structured-token-v1')
                """, CHUNK_ID, USER_ID, KB_ID, DOC_ID, CHUNK_CONTENT, CHUNK_CONTENT.length(),
                ChunkVectorIdentityFactory.contentHash(CHUNK_CONTENT), VECTOR_ID);

        adminToken = issueToken(ADMIN_ID, "v11a_admin", "ADMIN");
        userToken = issueToken(USER_ID, "v11a_user", "USER");
        reset(dispatcher, llm, embeddings, vectors);
        when(embeddings.embed(any())).thenReturn(new EmbeddingVector(Collections.nCopies(1024, 0.1f)));
        when(vectors.search(any())).thenReturn(List.of(new VectorSearchHit(
                VECTOR_ID, CHUNK_ID, 0.91, ChunkVectorIdentityFactory.contentHash(CHUNK_CONTENT))));
    }

    @Test
    void a01CapabilityGateConfigVersionAndStrictVsNativeModePersistence() throws Exception {
        JsonNode verifiedOpts = data(exchange(HttpMethod.GET, "/api/v1/agents/execution-options?modelName=" + VERIFIED_MODEL, userToken, null), 200);
        assertThat(verifiedOpts.path("capabilities").path("nativeToolCalling").asBoolean()).isTrue();
        assertThat(verifiedOpts.path("defaults").path("decisionProtocolMode").asText()).isEqualTo("STRICT_JSON");

        JsonNode unverifiedOpts = data(exchange(HttpMethod.GET, "/api/v1/agents/execution-options?modelName=" + UNVERIFIED_MODEL, userToken, null), 200);
        assertThat(unverifiedOpts.path("capabilities").path("nativeToolCalling").asBoolean()).isFalse();

        // Reject NATIVE_TOOL_CALL on unverified model
        ResponseEntity<String> rejected = exchange(HttpMethod.POST, "/api/v1/agents", userToken, Map.of(
                "name", "Unverified Native Agent",
                "systemPrompt", "Diagnose payment issues",
                "modelProvider", "openai-compatible",
                "modelName", UNVERIFIED_MODEL,
                "decisionProtocolMode", "NATIVE_TOOL_CALL"
        ));
        assertThat(rejected.getStatusCode().value()).isEqualTo(400);
        assertThat(json.readTree(rejected.getBody()).path("code").asText()).isEqualTo("DECISION_PROTOCOL_UNSUPPORTED");

        // Create verified Agent inheriting default, then publish v1, switch to NATIVE_TOOL_CALL, publish v2
        JsonNode created = data(exchange(HttpMethod.POST, "/api/v1/agents", userToken, Map.of(
                "name", "Hybrid Native Agent",
                "systemPrompt", "Diagnose payment issues",
                "modelProvider", "openai-compatible",
                "modelName", VERIFIED_MODEL,
                "maxSteps", 6,
                "maxToolCalls", 4,
                "maxTokens", 24000,
                "timeoutSeconds", 120
        )), 201);
        String agentId = created.path("id").asText();
        assertThat(created.path("decisionProtocolMode").isNull()).isTrue();
        bindKbAndTools(agentId, List.of(String.valueOf(ORDER_TOOL), String.valueOf(PAYMENT_TOOL)));

        JsonNode v1 = data(exchange(HttpMethod.POST, "/api/v1/agents/" + agentId + "/config-versions", userToken, Map.of()), 201);
        assertThat(v1.path("config").path("executionSettingsOverrides")).hasSize(5);

        JsonNode updated = data(exchange(HttpMethod.PATCH, "/api/v1/agents/" + agentId, userToken, Map.of(
                "decisionProtocolMode", "NATIVE_TOOL_CALL"
        )), 200);
        assertThat(updated.path("decisionProtocolMode").asText()).isEqualTo("NATIVE_TOOL_CALL");

        JsonNode v2 = data(exchange(HttpMethod.POST, "/api/v1/agents/" + agentId + "/config-versions", userToken, Map.of()), 201);
        assertThat(v2.path("config").path("executionSettingsOverrides").path("decisionProtocolMode").asText())
                .isEqualTo("NATIVE_TOOL_CALL");
        assertThat(v2.path("configHash").asText()).isNotEqualTo(v1.path("configHash").asText());
    }

    @Test
    void a02AndA03HybridNativeToolCallingAndStrictJsonDualModeExecutionAndAudit() throws Exception {
        String mcpToolId = registerSyncAndEnableMcpChannelTool();
        String mcpCode = "mcp__demo_pay__payment_channel_status_query";

        JsonNode agent = data(exchange(HttpMethod.POST, "/api/v1/agents", userToken, Map.of(
                "name", "Dual Mode Agent",
                "systemPrompt", "Diagnose payment issues accurately.",
                "modelProvider", "openai-compatible",
                "modelName", VERIFIED_MODEL,
                "maxSteps", 6,
                "maxToolCalls", 4,
                "maxTokens", 24000,
                "timeoutSeconds", 120,
                "decisionResponseFormat", "JSON_OBJECT",
                "decisionProtocolMode", "STRICT_JSON"
        )), 201);
        String agentId = agent.path("id").asText();
        bindKbAndTools(agentId, List.of(String.valueOf(ORDER_TOOL), mcpToolId));
        String strictVersionId = data(exchange(HttpMethod.POST, "/api/v1/agents/" + agentId + "/config-versions",
                userToken, Map.of()), 201).path("configVersionId").asText();

        data(exchange(HttpMethod.PATCH, "/api/v1/agents/" + agentId, userToken, Map.of(
                "decisionProtocolMode", "NATIVE_TOOL_CALL"
        )), 200);
        String nativeVersionId = data(exchange(HttpMethod.POST, "/api/v1/agents/" + agentId + "/config-versions",
                userToken, Map.of()), 201).path("configVersionId").asText();

        // Execute NATIVE_TOOL_CALL task hitting both BUILTIN order_query and real loopback demo MCP Server
        List<LlmToolChatRequest> capturedNativeRequests = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger nativeTurn = new AtomicInteger();
        when(llm.chatWithTools(any())).thenAnswer(inv -> {
            LlmToolChatRequest req = inv.getArgument(0);
            capturedNativeRequests.add(req);
            int turn = nativeTurn.getAndIncrement();
            if (turn == 0) {
                return new LlmToolChatResult(null,
                        List.of(new LlmToolCall("tc_1", "order_query", "{\"orderNo\":\"order_1024\"}")),
                        VERIFIED_MODEL, "tool_calls", LlmTokenUsage.known(180, 22, 202), "req-n1", 10);
            }
            if (turn == 1) {
                return new LlmToolChatResult(null,
                        List.of(new LlmToolCall("tc_2", mcpCode, "{\"channelCode\":\"ALIPAY\"}")),
                        VERIFIED_MODEL, "tool_calls", LlmTokenUsage.known(220, 24, 244), "req-n2", 11);
            }
            return new LlmToolChatResult("Order and MCP channel facts gathered; generate final report citing [S1].",
                    List.of(), VERIFIED_MODEL, "stop", LlmTokenUsage.known(260, 28, 288), "req-n3", 9);
        });
        when(llm.chat(any())).thenReturn(new LlmChatResult(
                "order_1024 failed with ALIPAY channel status confirmed via MCP and knowledge guide [S1].",
                VERIFIED_MODEL, "stop", LlmTokenUsage.known(300, 45, 345), "req-final-n", 12));

        JsonNode nativeTask = createTask(agentId, "v11a-native-1", "Analyze order_1024", nativeVersionId);
        long nativeTaskId = nativeTask.path("taskId").asLong();
        runner.run(nativeTaskId);

        JsonNode nativeTrace = data(exchange(HttpMethod.GET, "/api/v1/tasks/" + nativeTaskId + "/trace", userToken, null), 200);
        assertThat(nativeTrace.path("task").path("status").asText())
                .as("nativeTask=%s", nativeTrace.path("task"))
                .isEqualTo("COMPLETED");
        assertThat(nativeTrace.path("task").path("terminationReason").asText()).isEqualTo("ANSWERED");
        assertThat(nativeTrace.path("executionSnapshot").path("executionSettings").path("decisionProtocolMode").asText())
                .isEqualTo("NATIVE_TOOL_CALL");
        assertThat(nativeTrace.path("task").path("configuration").path("effectiveConfigHash").asText())
                .isEqualTo(ConfigCanonicalJson.effectiveConfigHash(nativeTrace.path("executionSnapshot")));
        assertThat(nativeTrace.toString()).doesNotContain(SECRET, "127.0.0.1:" + demoPort);
        assertThat(capturedNativeRequests).hasSize(3);
        assertThat(capturedNativeRequests).allSatisfy(req -> assertThat(req.parallelToolCalls()).isFalse());

        List<JsonNode> nativeDecisions = new ArrayList<>();
        List<JsonNode> nativeFinals = new ArrayList<>();
        List<String> executedToolCodes = new ArrayList<>();
        for (JsonNode step : nativeTrace.path("steps")) {
            for (JsonNode call : step.path("llmCalls")) {
                if ("DECISION".equals(call.path("callType").asText())) nativeDecisions.add(call);
                if ("FINAL_GENERATION".equals(call.path("callType").asText())) nativeFinals.add(call);
            }
            for (JsonNode toolCall : step.path("toolCalls")) {
                assertThat(toolCall.path("status").asText()).isEqualTo("SUCCESS");
                executedToolCodes.add(toolCall.path("toolCode").asText());
            }
        }
        assertThat(nativeDecisions).hasSize(3);
        assertThat(nativeFinals).hasSize(1);
        assertThat(executedToolCodes).containsExactly("order_query", mcpCode);
        assertThat(nativeDecisions).allSatisfy(call -> {
            assertThat(call.path("requestSnapshot").path("decisionProtocolMode").asText()).isEqualTo("NATIVE_TOOL_CALL");
            assertThat(call.path("requestSnapshot").path("parallelToolCalls").asBoolean()).isFalse();
            assertThat(call.path("requestSnapshot").path("tools")).hasSize(2);
            assertThat(call.path("requestSnapshot").has("responseFormat")).isFalse();
        });

        JsonNode episode = data(exchange(HttpMethod.GET, "/api/v1/tasks/" + nativeTaskId + "/episode", userToken, null), 200);
        assertThat(episode.path("completeness").path("status").asText()).isEqualTo("COMPLETE");

        // Now execute STRICT_JSON using the frozen strict configVersionId on the exact same Agent
        reset(llm);
        AtomicInteger strictTurn = new AtomicInteger();
        when(llm.chat(any())).thenAnswer(inv -> {
            LlmChatRequest req = inv.getArgument(0);
            int turn = strictTurn.getAndIncrement();
            if (turn == 0) {
                assertThat(req.responseFormat()).isEqualTo("json_object");
                return new LlmChatResult(
                        "{\"type\":\"CALL_TOOL\",\"toolCode\":\"order_query\",\"arguments\":{\"orderNo\":\"order_1024\"},\"reason\":\"check order\"}",
                        VERIFIED_MODEL, "stop", LlmTokenUsage.known(150, 25, 175), "req-s1", 8);
            }
            if (turn == 1) {
                return new LlmChatResult(
                        "{\"type\":\"FINISH\",\"answerPlan\":\"Summarize order_1024\"}",
                        VERIFIED_MODEL, "stop", LlmTokenUsage.known(180, 15, 195), "req-s2", 8);
            }
            return new LlmChatResult(
                    "Strict JSON mode completed order_1024 diagnosis [S1].",
                    VERIFIED_MODEL, "stop", LlmTokenUsage.known(200, 30, 230), "req-s-final", 9);
        });

        JsonNode strictTask = createTask(agentId, "v11a-strict-1", "Analyze order_1024", strictVersionId);
        long strictTaskId = strictTask.path("taskId").asLong();
        runner.run(strictTaskId);

        JsonNode strictTrace = data(exchange(HttpMethod.GET, "/api/v1/tasks/" + strictTaskId + "/trace", userToken, null), 200);
        assertThat(strictTrace.path("task").path("status").asText()).isEqualTo("COMPLETED");
        assertThat(strictTrace.path("executionSnapshot").path("executionSettings").path("decisionProtocolMode").asText())
                .isEqualTo("STRICT_JSON");
        assertThat(strictTrace.path("task").path("configuration").path("effectiveConfigHash").asText())
                .isNotEqualTo(nativeTrace.path("task").path("configuration").path("effectiveConfigHash").asText());
    }

    @Test
    void a04NativeToolCallingRejectsParallelUnboundMalformedAndDuplicateLoop() throws Exception {
        JsonNode agent = data(exchange(HttpMethod.POST, "/api/v1/agents", userToken, Map.of(
                "name", "Guard Native Agent",
                "systemPrompt", "Diagnose payment issues.",
                "modelProvider", "openai-compatible",
                "modelName", VERIFIED_MODEL,
                "maxSteps", 6,
                "maxToolCalls", 4,
                "maxTokens", 24000,
                "timeoutSeconds", 120,
                "decisionProtocolMode", "NATIVE_TOOL_CALL"
        )), 201);
        String agentId = agent.path("id").asText();
        bindKbAndTools(agentId, List.of(String.valueOf(ORDER_TOOL)));

        // Parallel tool calls rejected
        when(llm.chatWithTools(any())).thenReturn(new LlmToolChatResult(null, List.of(
                new LlmToolCall("c1", "order_query", "{\"orderNo\":\"order_1024\"}"),
                new LlmToolCall("c2", "order_query", "{\"orderNo\":\"order_1025\"}")),
                VERIFIED_MODEL, "tool_calls", LlmTokenUsage.known(90, 20, 110), "r-par", 5));
        long parallelTaskId = createTask(agentId, "v11a-par", "Check", null).path("taskId").asLong();
        runner.run(parallelTaskId);
        JsonNode parallelDetail = data(exchange(HttpMethod.GET, "/api/v1/tasks/" + parallelTaskId, userToken, null), 200);
        assertThat(parallelDetail.path("status").asText()).isEqualTo("FAILED");
        assertThat(parallelDetail.path("errorCode").asText()).isEqualTo("AGENT_INVALID_DECISION");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM tool_call_log WHERE task_id = ?", Integer.class, parallelTaskId))
                .isZero();

        // Unbound tool rejected
        when(llm.chatWithTools(any())).thenReturn(new LlmToolChatResult(null, List.of(
                new LlmToolCall("c1", "payment_log_query", "{\"orderNo\":\"order_1024\"}")),
                VERIFIED_MODEL, "tool_calls", LlmTokenUsage.known(90, 20, 110), "r-unb", 5));
        long unboundTaskId = createTask(agentId, "v11a-unb", "Check", null).path("taskId").asLong();
        runner.run(unboundTaskId);
        JsonNode unboundDetail = data(exchange(HttpMethod.GET, "/api/v1/tasks/" + unboundTaskId, userToken, null), 200);
        assertThat(unboundDetail.path("status").asText()).isEqualTo("FAILED");
        assertThat(unboundDetail.path("errorCode").asText()).isEqualTo("AGENT_INVALID_DECISION");

        // Duplicate tool loop: 1st executes, 2nd reuses cache, 3rd aborts with AGENT_DUPLICATE_TOOL_LOOP
        when(llm.chatWithTools(any())).thenReturn(new LlmToolChatResult(null, List.of(
                new LlmToolCall("c1", "order_query", "{\"orderNo\":\"order_1024\"}")),
                VERIFIED_MODEL, "tool_calls", LlmTokenUsage.known(90, 20, 110), "r-dup", 5));
        long dupTaskId = createTask(agentId, "v11a-dup", "Check", null).path("taskId").asLong();
        runner.run(dupTaskId);
        JsonNode dupDetail = data(exchange(HttpMethod.GET, "/api/v1/tasks/" + dupTaskId, userToken, null), 200);
        assertThat(dupDetail.path("status").asText()).isEqualTo("FAILED");
        assertThat(dupDetail.path("errorCode").asText()).isEqualTo("AGENT_DUPLICATE_TOOL_LOOP");
        assertThat(dupDetail.path("toolCallsUsed").asInt()).isEqualTo(1);
    }

    private String registerSyncAndEnableMcpChannelTool() throws Exception {
        JsonNode server = data(exchange(HttpMethod.POST, "/api/v1/mcp-servers", adminToken, Map.of(
                "serverCode", "demo_pay",
                "name", "Demo Pay MCP",
                "description", "Demo payment channel server",
                "transportType", "STREAMABLE_HTTP",
                "endpointUrl", "http://127.0.0.1:" + demoPort + "/mcp",
                "authType", "BEARER_TOKEN",
                "secretRef", SECRET_REF,
                "timeoutMs", 5000,
                "maxTools", 16
        )), 201);
        String serverId = server.path("id").asText();
        data(exchange(HttpMethod.POST, "/api/v1/mcp-servers/" + serverId + "/sync", adminToken, Map.of()), 200);
        JsonNode tools = data(exchange(HttpMethod.GET, "/api/v1/mcp-servers/" + serverId + "/tools", adminToken, null), 200);
        String channelToolId = null;
        for (JsonNode tool : tools) {
            if ("mcp__demo_pay__payment_channel_status_query".equals(tool.path("toolCode").asText())) {
                channelToolId = tool.path("id").asText();
                break;
            }
        }
        assertThat(channelToolId).isNotNull();
        data(exchange(HttpMethod.POST, "/api/v1/tools/" + channelToolId + "/enable", adminToken, Map.of()), 200);
        return channelToolId;
    }

    private void bindKbAndTools(String agentId, List<String> toolIds) throws Exception {
        data(exchange(HttpMethod.PUT, "/api/v1/agents/" + agentId + "/knowledge-bases", userToken,
                Map.of("knowledgeBaseIds", List.of(String.valueOf(KB_ID)))), 200);
        data(exchange(HttpMethod.PUT, "/api/v1/agents/" + agentId + "/tools", userToken,
                Map.of("toolIds", toolIds)), 200);
    }

    private JsonNode createTask(String agentId, String idempotencyKey, String userInput, String configVersionId)
            throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("userInput", userInput);
        if (configVersionId != null) {
            body.put("configVersionId", configVersionId);
        }
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(userToken);
        headers.set("Idempotency-Key", idempotencyKey);
        ResponseEntity<String> response = http.exchange(
                "/api/v1/agents/" + agentId + "/tasks",
                HttpMethod.POST,
                new HttpEntity<>(json.writeValueAsString(body), headers),
                String.class
        );
        return data(response, 201);
    }

    private ResponseEntity<String> exchange(HttpMethod method, String path, String token, Object body)
            throws Exception {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(token);
        String payload = null;
        if (body != null) {
            headers.setContentType(MediaType.APPLICATION_JSON);
            payload = json.writeValueAsString(body);
        }
        return http.exchange(path, method, new HttpEntity<>(payload, headers), String.class);
    }

    private JsonNode data(ResponseEntity<String> response, int expectedStatus) throws Exception {
        assertThat(response.getStatusCode().value())
                .as("body=%s", response.getBody())
                .isEqualTo(expectedStatus);
        JsonNode root = json.readTree(response.getBody());
        assertThat(root.path("code").asText()).isEqualTo("OK");
        return root.path("data");
    }

    private String issueToken(long id, String username, String role) {
        AppUser user = new AppUser();
        user.setId(id);
        user.setUsername(username);
        user.setRole(role);
        user.setStatus("ACTIVE");
        return jwt.issueAccessToken(user).value();
    }

    private static Path resolveRepoRoot() {
        Path cwd = Paths.get("").toAbsolutePath();
        if (Files.isRegularFile(cwd.resolve("demo-mcp-server/server.py"))) {
            return cwd;
        }
        return cwd.getParent();
    }

    private static void waitForDemoHealth() throws Exception {
        URI health = URI.create("http://127.0.0.1:" + demoPort + "/health");
        for (int i = 0; i < 60; i++) {
            try {
                HttpResponse<String> res = DEMO_HTTP.send(
                        HttpRequest.newBuilder(health).GET().timeout(Duration.ofSeconds(1)).build(),
                        HttpResponse.BodyHandlers.ofString()
                );
                if (res.statusCode() == 200) return;
            } catch (IOException ignored) {
                Thread.sleep(100);
            }
        }
        throw new IllegalStateException("demo-mcp-server failed to start");
    }
}
