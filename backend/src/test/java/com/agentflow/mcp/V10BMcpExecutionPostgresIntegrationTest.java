package com.agentflow.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

import com.agentflow.agent.configversion.ConfigCanonicalJson;
import com.agentflow.agent.engine.TaskExternalCallDeadline;
import com.agentflow.agent.task.dispatch.TaskDispatcher;
import com.agentflow.agent.task.execution.TaskRunner;
import com.agentflow.agent.task.model.AgentTask;
import com.agentflow.agent.task.service.AgentTaskQueryService;
import com.agentflow.infra.llm.LlmChatRequest;
import com.agentflow.infra.llm.LlmChatResult;
import com.agentflow.infra.llm.LlmGateway;
import com.agentflow.infra.llm.LlmTokenUsage;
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
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;
import org.awaitility.Awaitility;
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
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** Real disposable PostgreSQL plus a real loopback demo server for V1.0-B MCP execution. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@EnabledIfSystemProperty(named = "agentflow.postgres.integration", matches = "true")
class V10BMcpExecutionPostgresIntegrationTest {

    static final long ADMIN_ID = 8201L;
    static final long USER_ID = 8202L;
    static final long AGENT_ID = 8203L;
    static final long KB_ID = 8204L;
    static final long DOC_ID = 8205L;
    static final long CHUNK_ID = 8206L;
    static final long ORDER_TOOL = 270000000000000001L;
    static final long PAYMENT_TOOL = 280000000000000001L;
    static final long REPORT_TOOL = 290000000000000001L;

    static final String SECRET = "v10b-top-secret-demo-token";
    static final String SECRET_REF = "agentflow.mcp.secrets.demo-token";
    static final String PAYMENT_REMOTE = "payment_channel_status_query";
    static final String MERCHANT_REMOTE = "merchant_risk_policy_query";
    static final String CHUNK_CONTENT =
            "Payment timeout requires checking order status and payment channel health.";
    static final String FINISH =
            "{\"type\":\"FINISH\",\"answerPlan\":\"Summarize recorded facts\"}";
    static final String VECTOR_ID = "82000000-0000-0000-0000-000000000006";

    static final HttpClient DEMO_HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(2))
            .build();
    static final ObjectMapper FAULT_JSON = new ObjectMapper();

    static volatile Process demoProcess;
    static volatile int demoPort;

    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtService jwt;
    @Autowired ObjectMapper json;
    @Autowired TaskRunner runner;
    @Autowired TaskExternalCallDeadline externalCalls;
    @Autowired AgentTaskQueryService taskQuery;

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
        registry.add("agentflow.mcp.require-https", () -> "true");
        registry.add("agentflow.mcp.allow-loopback-for-local", () -> "true");
        registry.add("agentflow.mcp.allowed-hosts", () -> "127.0.0.1:" + demoPort);
        registry.add("agentflow.mcp.secrets.demo-token", () -> SECRET);
        registry.add("agentflow.mcp.max-response-bytes", () -> "262144");
        registry.add("agentflow.task.execution.max-concurrent-external-calls", () -> "4");
        registry.add("mybatis-plus.configuration.log-impl", () -> "org.apache.ibatis.logging.nologging.NoLoggingImpl");
        registry.add("logging.level.com.agentflow", () -> "WARN");
    }

    @BeforeAll
    static void startDemoServer() throws Exception {
        Path script = resolveRepoRoot().resolve("demo-mcp-server/server.py");
        assertThat(Files.isRegularFile(script)).as("demo-mcp-server/server.py must exist").isTrue();
        demoPort = freePort();
        ProcessBuilder builder = new ProcessBuilder(
                "python3", script.toString(), "--host", "127.0.0.1", "--port",
                String.valueOf(demoPort), "--bearer-token", SECRET, "--enable-fault-controls");
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        demoProcess = builder.start();
        waitForHealth();
    }

    @AfterAll
    static void stopDemoServer() {
        Process process = demoProcess;
        demoProcess = null;
        if (process == null) {
            return;
        }
        process.destroy();
        try {
            if (!process.waitFor(5, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        demoPost("/_test/reset", Map.of());
        jdbc.execute("TRUNCATE agent_app, knowledge_base CASCADE");
        jdbc.update("DELETE FROM demo_support_ticket");
        jdbc.update("DELETE FROM approval_request");
        jdbc.update("DELETE FROM policy_check_log");
        jdbc.update("DELETE FROM tool_call_log");
        jdbc.update("DELETE FROM tool_definition WHERE type = 'MCP'");
        jdbc.update("DELETE FROM mcp_server");
        jdbc.update("DELETE FROM app_user");
        jdbc.update("UPDATE tool_definition SET status='ACTIVE', deleted_at=NULL WHERE id=?", ORDER_TOOL);
        jdbc.update("""
                INSERT INTO app_user(id, username, email, password_hash, display_name, role)
                VALUES (?, 'v10b-admin', 'v10b-admin@example.test', 'hash', 'V10B Admin', 'ADMIN'),
                       (?, 'v10b-user', 'v10b-user@example.test', 'hash', 'V10B User', 'USER')
                """, ADMIN_ID, USER_ID);
        jdbc.update("""
                INSERT INTO agent_app(id, user_id, name, system_prompt, model_provider, model_name,
                    max_steps, max_tool_calls, max_tokens, timeout_seconds)
                VALUES (?, ?, 'V10B Agent', 'Use frozen payment evidence.', 'openai-compatible',
                    'controlled-model', 8, 5, 50000, 120)
                """, AGENT_ID, USER_ID);
        jdbc.update("INSERT INTO knowledge_base(id, user_id, name) VALUES (?, ?, 'V10B Knowledge')",
                KB_ID, USER_ID);
        jdbc.update("""
                INSERT INTO knowledge_document(id, user_id, knowledge_base_id, file_name, file_type,
                    mime_type, file_size, storage_bucket, storage_object_key, parse_status, vector_generation)
                VALUES (?, ?, ?, 'payment.txt', 'TXT', 'text/plain', 76, 'test', 'v10b-payment',
                    'COMPLETED', 1)
                """, DOC_ID, USER_ID, KB_ID);
        jdbc.update("""
                INSERT INTO knowledge_chunk(id, user_id, knowledge_base_id, document_id, chunk_index,
                    content, char_count, token_count, vectorization_status, content_hash, vector_id,
                    vector_generation, chunk_strategy_version)
                VALUES (?, ?, ?, ?, 0, ?, ?, 12, 'COMPLETED', ?, ?, 1, 'structured-token-v1')
                """, CHUNK_ID, USER_ID, KB_ID, DOC_ID, CHUNK_CONTENT, CHUNK_CONTENT.length(),
                ChunkVectorIdentityFactory.contentHash(CHUNK_CONTENT), VECTOR_ID);
        jdbc.update("""
                INSERT INTO agent_knowledge_binding(id, user_id, agent_id, knowledge_base_id, priority)
                VALUES (8207, ?, ?, ?, 0)
                """, USER_ID, AGENT_ID, KB_ID);

        reset(dispatcher, llm, embeddings, vectors);
        when(embeddings.embed(any())).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return new EmbeddingVector(Collections.nCopies(1024, 0.1f));
        });
        when(vectors.search(any())).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return List.of(new VectorSearchHit(VECTOR_ID, CHUNK_ID, 0.9,
                    ChunkVectorIdentityFactory.contentHash(CHUNK_CONTENT)));
        });

        adminToken = token(ADMIN_ID);
        userToken = token(USER_ID);
    }

    @Test
    void b01AndB02DiscoveryBindingSnapshotAndConfigVersion() throws Exception {
        JsonNode registered = register("v10b-demo", endpoint(), "BEARER_TOKEN", SECRET_REF);
        long serverId = Long.parseLong(registered.path("id").asText());
        assertThat(registered.path("name").asText()).isEqualTo("Server v10b-demo");
        assertThat(sync(serverId).path("syncStatus").asText()).isEqualTo("SUCCESS");
        long paymentToolId = toolId(serverId, PAYMENT_REMOTE);
        long merchantToolId = toolId(serverId, MERCHANT_REMOTE);

        JsonNode disabledTools = data(get(userToken, "/api/v1/tools"), 200);
        assertThat(findTool(disabledTools, paymentToolId)).isNull();
        assertThat(findTool(disabledTools, merchantToolId)).isNull();
        error(put(userToken, "/api/v1/agents/" + AGENT_ID + "/tools",
                Map.of("toolIds", List.of(String.valueOf(paymentToolId)))), 409, "AGENT_BINDING_INVALID");

        for (long toolId : List.of(paymentToolId, merchantToolId)) {
            assertThat(data(post(adminToken, "/api/v1/tools/" + toolId + "/enable", Map.of()), 200)
                    .path("status").asText()).isEqualTo("ACTIVE");
        }
        JsonNode tools = data(get(userToken, "/api/v1/tools"), 200);
        for (long toolId : List.of(paymentToolId, merchantToolId)) {
            JsonNode tool = findTool(tools, toolId);
            assertThat(tool).isNotNull();
            assertThat(tool.path("type").asText()).isEqualTo("MCP");
            assertThat(tool.path("mcpServerCode").asText()).isEqualTo("v10b-demo");
            assertThat(tool.path("mcpServerName").asText()).isEqualTo("Server v10b-demo");
            assertThat(tool.path("readonly").asBoolean()).isTrue();
            assertThat(tool.path("config").isMissingNode()).isTrue();
            assertThat(tool.toString()).doesNotContain(SECRET, SECRET_REF, endpoint());
        }

        error(post(adminToken, "/api/v1/tools/" + paymentToolId + "/test", Map.of()),
                400, "COMMON_PARAM_INVALID");
        assertThat(jdbc.queryForObject(
                "SELECT status FROM tool_call_log WHERE tool_id = ? ORDER BY id DESC LIMIT 1",
                String.class, paymentToolId)).isEqualTo("REJECTED");

        error(put(userToken, "/api/v1/agents/" + AGENT_ID + "/tools",
                Map.of("toolIds", List.of(String.valueOf(REPORT_TOOL)))), 409, "AGENT_BINDING_INVALID");
        JsonNode bound = data(put(userToken, "/api/v1/agents/" + AGENT_ID + "/tools",
                Map.of("toolIds", List.of(String.valueOf(ORDER_TOOL), String.valueOf(paymentToolId),
                        String.valueOf(merchantToolId)))), 200);
        assertThat(bound.path("toolIds")).hasSize(3);

        JsonNode version = data(post(userToken,
                "/api/v1/agents/" + AGENT_ID + "/config-versions", Map.of()), 201);
        HttpHeaders headers = headers(userToken);
        headers.set("Idempotency-Key", "v10b-b01");
        Map<String, Object> taskBody = new LinkedHashMap<>();
        taskBody.put("userInput", "Check the payment timeout for order_1024.");
        taskBody.put("configVersionId", version.path("configVersionId").asText());
        JsonNode task = data(http.exchange("/api/v1/agents/" + AGENT_ID + "/tasks", HttpMethod.POST,
                new HttpEntity<>(taskBody, headers), JsonNode.class), 201);
        long taskId = task.path("taskId").asLong();

        JsonNode trace = data(get(userToken, "/api/v1/tasks/" + taskId + "/trace"), 200);
        JsonNode snapshot = trace.path("executionSnapshot");
        assertThat(snapshot.path("snapshotVersion").asText()).isEqualTo("agent-task-snapshot-v2");
        assertThat(snapshot.path("tools")).hasSize(3);
        int mcpCount = 0;
        for (JsonNode tool : snapshot.path("tools")) {
            if (!"MCP".equals(tool.path("toolType").asText())) {
                continue;
            }
            mcpCount++;
            assertThat(tool.path("mcpServerId").asText()).isEqualTo(String.valueOf(serverId));
            assertThat(tool.path("mcpServerCode").asText()).isEqualTo("v10b-demo");
            assertThat(tool.path("config").isMissingNode()).isTrue();
            assertThat(tool.toString()).doesNotContain(SECRET, SECRET_REF, endpoint());
        }
        assertThat(mcpCount).isEqualTo(2);
        assertThat(snapshot.toString()).doesNotContain(SECRET, SECRET_REF, endpoint());
        assertThat(trace.path("task").path("configuration").path("effectiveConfigHash").asText())
                .isEqualTo(ConfigCanonicalJson.effectiveConfigHash(snapshot));

        JsonNode unbound = data(put(userToken, "/api/v1/agents/" + AGENT_ID + "/tools",
                Map.of("toolIds", List.of())), 200);
        assertThat(unbound.path("toolIds")).isEmpty();
        JsonNode reread = data(get(userToken, "/api/v1/tasks/" + taskId + "/trace"), 200);
        assertThat(reread.path("executionSnapshot").path("tools")).hasSize(3);
    }

    @Test
    void b10HistoricalLegacySnapshotProjection() throws Exception {
        long taskId = 8299L;
        long stepId = 8298L;
        long callId = 8297L;
        String legacySnapshot = """
                {"snapshotVersion":"agent-task-snapshot-v1",
                 "agent":{"agentId":"8203","systemPrompt":"Legacy","status":"ACTIVE","maxDecisionTurns":6,"maxToolCalls":4,"maxTotalTokens":8000,"timeoutSeconds":120},
                 "runtime":{"decisionProtocolVersion":"agent-decision-json-v1","promptRulesVersion":"agent-runtime-rules-v1","applicationRevision":"legacy"},
                 "chatModel":{"profileCode":"openai-compatible-default","provider":"openai-compatible","model":"legacy-model","temperature":0.2,"topP":0.8,"contextWindow":32768,"supportsUsage":true},
                 "retrieval":{"knowledgeBases":[],"topK":5,"similarityThreshold":0.2,"useRerank":false},
                 "tools":[{"toolId":"270000000000000001","toolCode":"order_query","name":"Order Query","description":"Read order","inputSchema":{"type":"object"},"inputSchemaHash":"h","implementationVersion":"builtin-v1","timeoutMs":3000}]}
                """;
        jdbc.update("""
                INSERT INTO agent_task(id,user_id,agent_id,client_request_id,request_fingerprint,status,termination_reason,
                    user_input,execution_snapshot,max_decision_turns,max_tool_calls,max_total_tokens,reserved_final_tokens,
                    final_answer,started_at,completed_at,last_event_sequence,created_at,updated_at,input_tokens,output_tokens,
                    total_tokens,token_usage_quality)
                VALUES (?,?,?,'v10b-legacy',repeat('a',64),'COMPLETED','ANSWERED','Legacy question',?::jsonb,
                    6,4,8000,1000,'Legacy answer','2026-09-11T00:00:01Z','2026-09-11T00:00:02Z',2,
                    '2026-09-11T00:00:00Z','2026-09-11T00:00:02Z',10,5,15,'EXACT')
                """, taskId, USER_ID, AGENT_ID, legacySnapshot);
        jdbc.update("""
                INSERT INTO agent_step(id,task_id,step_index,step_type,status,title,summary,started_at,ended_at,latency_ms,created_at)
                VALUES (?,?,0,'TOOL_CALL','SUCCESS','Tool','{}','2026-09-11T00:00:01Z','2026-09-11T00:00:02Z',5,'2026-09-11T00:00:01Z')
                """, stepId, taskId);
        jdbc.update("""
                INSERT INTO tool_call_log(id,task_id,step_id,tool_id,tool_code,tool_name,arguments,result,status,retry_count,latency_ms,started_at,finished_at,created_at)
                VALUES (?,?,?,?, 'order_query', 'Order Query', '{"orderNo":"order_1024"}'::jsonb, '{"success":true}'::jsonb, 'SUCCESS', 0, 5, '2026-09-11T00:00:01Z', '2026-09-11T00:00:02Z', '2026-09-11T00:00:01Z')
                """, callId, taskId, stepId, ORDER_TOOL);
        jdbc.update("""
                INSERT INTO agent_task_event(id,task_id,sequence_no,event_type,payload,created_at)
                VALUES (8296,?,1,'TASK_CREATED','{"status":"QUEUED"}'::jsonb,'2026-09-11T00:00:00Z'),
                       (8295,?,2,'TASK_COMPLETED','{"status":"COMPLETED","terminationReason":"ANSWERED"}'::jsonb,'2026-09-11T00:00:02Z')
                """, taskId, taskId);

        JsonNode trace = data(get(userToken, "/api/v1/tasks/" + taskId + "/trace"), 200);
        assertThat(trace.path("executionSnapshot").path("tools").get(0).has("toolType")).isFalse();
        JsonNode traceToolCall = trace.path("steps").get(0).path("toolCalls").get(0);
        assertThat(traceToolCall.path("toolType").asText()).isEqualTo("BUILTIN");
        assertThat(traceToolCall.path("mcpServerCode").isMissingNode() || traceToolCall.path("mcpServerCode").isNull()).isTrue();

        JsonNode episode = data(get(userToken, "/api/v1/tasks/" + taskId + "/episode"), 200);
        JsonNode episodeToolCall = episode.path("source").path("steps").get(0).path("toolCalls").get(0);
        assertThat(episodeToolCall.path("toolType").asText()).isEqualTo("BUILTIN");
        assertThat(episodeToolCall.path("mcpServerCode").isMissingNode() || episodeToolCall.path("mcpServerCode").isNull()).isTrue();
    }

    record DemoSetup(long serverId, long paymentToolId, long merchantToolId,
            String paymentCode, String merchantCode) {}

    DemoSetup setupDemoServer(String code) {
        long serverId = Long.parseLong(register(code, endpoint(), "BEARER_TOKEN", SECRET_REF)
                .path("id").asText());
        sync(serverId);
        long paymentToolId = toolId(serverId, PAYMENT_REMOTE);
        long merchantToolId = toolId(serverId, MERCHANT_REMOTE);
        for (long id : List.of(paymentToolId, merchantToolId)) {
            data(post(adminToken, "/api/v1/tools/" + id + "/enable", Map.of()), 200);
        }
        return new DemoSetup(serverId, paymentToolId, merchantToolId,
                "mcp__" + code + "__" + PAYMENT_REMOTE,
                "mcp__" + code + "__" + MERCHANT_REMOTE);
    }

    void bindTools(List<Long> ids) {
        data(put(userToken, "/api/v1/agents/" + AGENT_ID + "/tools",
                Map.of("toolIds", ids.stream().map(String::valueOf).toList())), 200);
    }

    long createTask(String key, String userInput) {
        HttpHeaders headers = headers(userToken);
        headers.set("Idempotency-Key", key);
        return data(http.exchange("/api/v1/agents/" + AGENT_ID + "/tasks", HttpMethod.POST,
                new HttpEntity<>(Map.of("userInput", userInput), headers), JsonNode.class), 201)
                .path("taskId").asLong();
    }

    void scriptLlm(List<LlmChatRequest> captured, IntFunction<String> replyByTurn) {
        AtomicInteger turn = new AtomicInteger();
        when(llm.chat(any())).thenAnswer(inv -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            LlmChatRequest req = inv.getArgument(0);
            captured.add(req);
            int idx = turn.getAndIncrement();
            return new LlmChatResult(replyByTurn.apply(idx), "controlled-model", "stop",
                    LlmTokenUsage.known(10, 5, 15), "v10b-" + idx, 5L);
        });
    }

    static String callTool(String toolCode, String argsJson) {
        return "{\"type\":\"CALL_TOOL\",\"toolCode\":\"" + toolCode + "\",\"arguments\":" + argsJson
                + ",\"reason\":\"inspect\"}";
    }

    static List<JsonNode> allToolCalls(JsonNode steps) {
        List<JsonNode> calls = new ArrayList<>();
        for (JsonNode step : steps) {
            for (JsonNode call : step.path("toolCalls")) {
                calls.add(call);
            }
        }
        return calls;
    }

    @Test
    void b03AndB10HybridExecutionJsonAndSseTraceEpisodeAndZeroLeakage() throws Exception {
        DemoSetup demo = setupDemoServer("v10b-hybrid");
        bindTools(List.of(ORDER_TOOL, demo.paymentToolId(), demo.merchantToolId()));
        long taskId = createTask("v10b-b03", "Diagnose order_1024 payment timeout.");

        List<LlmChatRequest> captured = new ArrayList<>();
        scriptLlm(captured, turn -> switch (turn) {
            case 0 -> callTool("order_query", "{\"orderNo\":\"order_1024\"}");
            case 1, 2 -> callTool(demo.paymentCode(),
                    "{\"channelCode\":\"ALIPAY\",\"windowMinutes\":30}");
            case 3 -> {
                try {
                    demoPost("/_test/faults", Map.of("sseResponse", true));
                } catch (Exception exception) {
                    throw new RuntimeException(exception);
                }
                yield callTool(demo.merchantCode(), "{\"orderNo\":\"order_1024\"}");
            }
            case 4 -> FINISH;
            default -> "Order 1024 failed with ALIPAY degraded and LOW merchant risk [S1].";
        });
        runner.run(taskId);

        AgentTask done = taskQuery.findById(taskId);
        assertThat(done.getStatus()).isEqualTo("COMPLETED");
        assertThat(done.getToolCallsUsed()).isEqualTo(3);
        assertThat(done.getFinalAnswer()).contains("[S1]");

        List<Map<String, Object>> logs = jdbc.queryForList(
                "SELECT status, retry_count FROM tool_call_log WHERE task_id = ?", taskId);
        assertThat(logs).hasSize(3);
        for (Map<String, Object> log : logs) {
            assertThat(log.get("status")).isEqualTo("SUCCESS");
            assertThat(((Number) log.get("retry_count")).intValue()).isEqualTo(0);
        }

        assertThat(captured.toString())
                .contains("UNTRUSTED_TOOL_RESULT", "\"reused\":true", "ALIPAY", "DEGRADED", "LOW")
                .doesNotContain(SECRET, SECRET_REF, endpoint(), "127.0.0.1:" + demoPort);

        JsonNode trace = data(get(userToken, "/api/v1/tasks/" + taskId + "/trace"), 200);
        JsonNode episode = data(get(userToken, "/api/v1/tasks/" + taskId + "/episode"), 200);
        List<JsonNode> traceCalls = allToolCalls(trace.path("steps"));
        List<JsonNode> episodeCalls = allToolCalls(episode.path("source").path("steps"));
        for (List<JsonNode> calls : List.of(traceCalls, episodeCalls)) {
            assertThat(calls).hasSize(3);
            assertThat(calls.get(0).path("toolType").asText()).isEqualTo("BUILTIN");
            assertThat(calls.get(0).path("mcpServerCode").isMissingNode() || calls.get(0).path("mcpServerCode").isNull()).isTrue();
            assertThat(calls.get(1).path("toolType").asText()).isEqualTo("MCP");
            assertThat(calls.get(1).path("mcpServerCode").asText()).isEqualTo("v10b-hybrid");
            assertThat(calls.get(2).path("toolType").asText()).isEqualTo("MCP");
            assertThat(calls.get(2).path("mcpServerCode").asText()).isEqualTo("v10b-hybrid");
        }
        assertThat(episode.path("completeness").path("status").asText()).isEqualTo("COMPLETE");
        assertThat(episode.path("completeness").path("missingSources")).isEmpty();
        assertThat(trace.toString()).doesNotContain(SECRET, SECRET_REF, endpoint(),
                "127.0.0.1:" + demoPort);
        assertThat(episode.toString()).doesNotContain(SECRET, SECRET_REF, endpoint(),
                "127.0.0.1:" + demoPort);

        String agentTaskRow = jdbc.queryForObject(
                "SELECT row_to_json(t)::text FROM agent_task t WHERE id = ?", String.class, taskId);
        assertThat(agentTaskRow).doesNotContain(SECRET, SECRET_REF, endpoint(),
                "127.0.0.1:" + demoPort);
        for (String table : List.of("tool_call_log", "llm_call_log", "agent_task_event")) {
            List<String> rows = jdbc.queryForList(
                    "SELECT row_to_json(t)::text FROM " + table + " t WHERE task_id = ?",
                    String.class, taskId);
            assertThat(String.join("\n", rows)).doesNotContain(SECRET, SECRET_REF, endpoint(),
                    "127.0.0.1:" + demoPort);
        }
    }

    @Test
    void b04KillSwitchServerAndToolDisableBlocksExecutionAndCachedReuse() throws Exception {
        DemoSetup demo = setupDemoServer("v10b-kill");
        bindTools(List.of(demo.paymentToolId()));

        long task1 = createTask("v10b-b04-srv", "Check channel.");
        data(post(adminToken, "/api/v1/mcp-servers/" + demo.serverId() + "/disable", Map.of()), 200);
        scriptLlm(new ArrayList<>(),
                turn -> callTool(demo.paymentCode(), "{\"channelCode\":\"ALIPAY\"}"));
        runner.run(task1);
        AgentTask failed1 = taskQuery.findById(task1);
        assertThat(failed1.getStatus()).isEqualTo("FAILED");
        assertThat(failed1.getErrorCode()).isEqualTo("MCP_SERVER_DISABLED");
        List<Map<String, Object>> logs1 = jdbc.queryForList(
                "SELECT status, error_code FROM tool_call_log WHERE task_id = ?", task1);
        assertThat(logs1).hasSize(1);
        assertThat(logs1.get(0).get("status")).isEqualTo("REJECTED");
        assertThat(logs1.get(0).get("error_code")).isEqualTo("MCP_SERVER_DISABLED");

        data(post(adminToken, "/api/v1/mcp-servers/" + demo.serverId() + "/enable", Map.of()), 200);
        long task2 = createTask("v10b-b04-tool", "Check channel.");
        data(post(adminToken, "/api/v1/tools/" + demo.paymentToolId() + "/disable", Map.of()), 200);
        scriptLlm(new ArrayList<>(),
                turn -> callTool(demo.paymentCode(), "{\"channelCode\":\"ALIPAY\"}"));
        runner.run(task2);
        AgentTask failed2 = taskQuery.findById(task2);
        assertThat(failed2.getStatus()).isEqualTo("FAILED");
        assertThat(failed2.getErrorCode()).isEqualTo("TOOL_NOT_FOUND");
        List<Map<String, Object>> logs2 = jdbc.queryForList(
                "SELECT status, error_code FROM tool_call_log WHERE task_id = ?", task2);
        assertThat(logs2).hasSize(1);
        assertThat(logs2.get(0).get("status")).isEqualTo("REJECTED");
        assertThat(logs2.get(0).get("error_code")).isEqualTo("TOOL_NOT_FOUND");

        data(post(adminToken, "/api/v1/tools/" + demo.paymentToolId() + "/enable", Map.of()), 200);
        long task3 = createTask("v10b-b04-reuse", "Check channel twice.");
        scriptLlm(new ArrayList<>(), turn -> {
            if (turn == 0) {
                return callTool(demo.paymentCode(), "{\"channelCode\":\"ALIPAY\"}");
            }
            try {
                data(post(adminToken, "/api/v1/mcp-servers/" + demo.serverId() + "/disable",
                        Map.of()), 200);
            } catch (Exception exception) {
                throw new RuntimeException(exception);
            }
            return callTool(demo.paymentCode(), "{\"channelCode\":\"ALIPAY\"}");
        });
        runner.run(task3);
        AgentTask failed3 = taskQuery.findById(task3);
        assertThat(failed3.getStatus()).isEqualTo("FAILED");
        assertThat(failed3.getErrorCode()).isEqualTo("MCP_SERVER_DISABLED");
        List<Map<String, Object>> logs3 = jdbc.queryForList(
                "SELECT status FROM tool_call_log WHERE task_id = ?", task3);
        assertThat(logs3).hasSize(1);
        assertThat(logs3.get(0).get("status")).isEqualTo("SUCCESS");
    }

    @Test
    void b05RuntimeSchemaTamperAndDriftTriggersToolDefinitionChanged() throws Exception {
        DemoSetup demo = setupDemoServer("v10b-drift");
        bindTools(List.of(demo.paymentToolId()));

        long task1 = createTask("v10b-b05-tamper", "Check channel.");
        jdbc.update("UPDATE tool_definition SET input_schema = '{\"type\":\"object\",\"properties\":{\"channelCode\":{\"type\":\"string\"}},\"required\":[\"channelCode\"],\"additionalProperties\":false}'::jsonb WHERE id = ?", demo.paymentToolId());
        scriptLlm(new ArrayList<>(), turn -> callTool(demo.paymentCode(), "{\"channelCode\":\"ALIPAY\"}"));
        runner.run(task1);
        AgentTask failed1 = taskQuery.findById(task1);
        assertThat(failed1.getStatus()).isEqualTo("FAILED");
        assertThat(failed1.getErrorCode()).isEqualTo("TOOL_DEFINITION_CHANGED");
        List<Map<String, Object>> logs1 = jdbc.queryForList(
                "SELECT status, error_code FROM tool_call_log WHERE task_id = ?", task1);
        assertThat(logs1).hasSize(1);
        assertThat(logs1.get(0).get("status")).isEqualTo("REJECTED");
        assertThat(logs1.get(0).get("error_code")).isEqualTo("TOOL_DEFINITION_CHANGED");

        demoPost("/_test/faults", Map.of("schemaDrift", true));
        sync(demo.serverId());
        data(post(adminToken, "/api/v1/tools/" + demo.paymentToolId() + "/accept-drift", Map.of()), 200);
        data(post(adminToken, "/api/v1/tools/" + demo.paymentToolId() + "/enable", Map.of()), 200);
        long task2 = createTask("v10b-b05-upgrade", "Check channel with older schema.");
        demoPost("/_test/reset", Map.of());
        sync(demo.serverId());
        data(post(adminToken, "/api/v1/tools/" + demo.paymentToolId() + "/accept-drift", Map.of()), 200);
        data(post(adminToken, "/api/v1/tools/" + demo.paymentToolId() + "/enable", Map.of()), 200);
        scriptLlm(new ArrayList<>(), turn -> callTool(demo.paymentCode(), "{\"channelCode\":\"ALIPAY\"}"));
        runner.run(task2);
        AgentTask failed2 = taskQuery.findById(task2);
        assertThat(failed2.getStatus()).isEqualTo("FAILED");
        assertThat(failed2.getErrorCode()).isEqualTo("TOOL_DEFINITION_CHANGED");
        List<Map<String, Object>> logs2 = jdbc.queryForList(
                "SELECT status, error_code FROM tool_call_log WHERE task_id = ?", task2);
        assertThat(logs2).hasSize(1);
        assertThat(logs2.get(0).get("status")).isEqualTo("REJECTED");
        assertThat(logs2.get(0).get("error_code")).isEqualTo("TOOL_DEFINITION_CHANGED");

        long task3 = createTask("v10b-b05-flag", "Check channel drifted flag.");
        jdbc.update("UPDATE tool_definition SET config = jsonb_set(config, '{schemaDrifted}', 'true'::jsonb) WHERE id = ?", demo.paymentToolId());
        scriptLlm(new ArrayList<>(), turn -> callTool(demo.paymentCode(), "{\"channelCode\":\"ALIPAY\"}"));
        runner.run(task3);
        AgentTask failed3 = taskQuery.findById(task3);
        assertThat(failed3.getStatus()).isEqualTo("FAILED");
        assertThat(failed3.getErrorCode()).isEqualTo("MCP_TOOL_SCHEMA_DRIFT");
        List<Map<String, Object>> logs3 = jdbc.queryForList(
                "SELECT status, error_code FROM tool_call_log WHERE task_id = ?", task3);
        assertThat(logs3).hasSize(1);
        assertThat(logs3.get(0).get("status")).isEqualTo("REJECTED");
        assertThat(logs3.get(0).get("error_code")).isEqualTo("MCP_TOOL_SCHEMA_DRIFT");
    }

    @Test
    void b06ArgumentValidationAndRedirectGuard() throws Exception {
        DemoSetup demo = setupDemoServer("v10b-guard");
        bindTools(List.of(demo.paymentToolId()));

        long task1 = createTask("v10b-b06-arg", "Check invalid channel.");
        scriptLlm(new ArrayList<>(), turn -> callTool(demo.paymentCode(), "{\"channelCode\":\"INVALID_CHANNEL\"}"));
        runner.run(task1);
        AgentTask failed1 = taskQuery.findById(task1);
        assertThat(failed1.getStatus()).isEqualTo("FAILED");
        assertThat(failed1.getErrorCode()).isEqualTo("TOOL_ARGUMENT_INVALID");
        List<Map<String, Object>> logs1 = jdbc.queryForList(
                "SELECT status, error_code FROM tool_call_log WHERE task_id = ?", task1);
        assertThat(logs1).hasSize(1);
        assertThat(logs1.get(0).get("status")).isEqualTo("REJECTED");
        assertThat(logs1.get(0).get("error_code")).isEqualTo("TOOL_ARGUMENT_INVALID");

        demoPost("/_test/faults", Map.of("redirectTo", "http://169.254.169.254/latest/meta-data"));
        long task2 = createTask("v10b-b06-redirect", "Check redirected channel.");
        scriptLlm(new ArrayList<>(), turn -> callTool(demo.paymentCode(), "{\"channelCode\":\"ALIPAY\"}"));
        runner.run(task2);
        AgentTask failed2 = taskQuery.findById(task2);
        assertThat(failed2.getStatus()).isEqualTo("FAILED");
        assertThat(failed2.getErrorCode()).isEqualTo("MCP_ENDPOINT_NOT_ALLOWED");
        List<Map<String, Object>> logs2 = jdbc.queryForList(
                "SELECT status, error_code FROM tool_call_log WHERE task_id = ?", task2);
        assertThat(logs2).hasSize(1);
        assertThat(logs2.get(0).get("status")).isEqualTo("FAILED");
        assertThat(logs2.get(0).get("error_code")).isEqualTo("MCP_ENDPOINT_NOT_ALLOWED");
    }

    @Test
    void b07RemoteFailureClassificationIsErrorInvalidJsonRpcAndOversizedTransport() throws Exception {
        DemoSetup demo = setupDemoServer("v10b-faults");
        bindTools(List.of(demo.paymentToolId()));

        demoPost("/_test/faults", Map.of("isErrorTool", List.of(PAYMENT_REMOTE)));
        long task1 = createTask("v10b-b07-iserror", "Check failing channel.");
        scriptLlm(new ArrayList<>(),
                turn -> callTool(demo.paymentCode(), "{\"channelCode\":\"ALIPAY\"}"));
        runner.run(task1);
        AgentTask failed1 = taskQuery.findById(task1);
        assertThat(failed1.getStatus()).isEqualTo("FAILED");
        assertThat(failed1.getErrorCode()).isEqualTo("MCP_TOOL_EXECUTION_FAILED");
        List<Map<String, Object>> logs1 = jdbc.queryForList(
                "SELECT status, error_code, retry_count FROM tool_call_log WHERE task_id = ?", task1);
        assertThat(logs1).hasSize(1);
        assertThat(logs1.get(0).get("status")).isEqualTo("FAILED");
        assertThat(logs1.get(0).get("error_code")).isEqualTo("MCP_TOOL_EXECUTION_FAILED");
        assertThat(((Number) logs1.get(0).get("retry_count")).intValue()).isEqualTo(0);

        demoPost("/_test/reset", Map.of());
        demoPost("/_test/faults", Map.of("invalidJsonRpc", true));
        long task2 = createTask("v10b-b07-invalidrpc", "Check invalid rpc.");
        scriptLlm(new ArrayList<>(),
                turn -> callTool(demo.paymentCode(), "{\"channelCode\":\"ALIPAY\"}"));
        runner.run(task2);
        AgentTask failed2 = taskQuery.findById(task2);
        assertThat(failed2.getStatus()).isEqualTo("FAILED");
        assertThat(failed2.getErrorCode()).isEqualTo("MCP_PROTOCOL_ERROR");
        List<Map<String, Object>> logs2 = jdbc.queryForList(
                "SELECT status, error_code FROM tool_call_log WHERE task_id = ?", task2);
        assertThat(logs2).hasSize(1);
        assertThat(logs2.get(0).get("status")).isEqualTo("FAILED");
        assertThat(logs2.get(0).get("error_code")).isEqualTo("MCP_PROTOCOL_ERROR");

        demoPost("/_test/reset", Map.of());
        demoPost("/_test/faults", Map.of("oversizedBytes", 300000));
        long task3 = createTask("v10b-b07-oversized", "Check oversized transport.");
        scriptLlm(new ArrayList<>(),
                turn -> callTool(demo.paymentCode(), "{\"channelCode\":\"ALIPAY\"}"));
        runner.run(task3);
        AgentTask failed3 = taskQuery.findById(task3);
        assertThat(failed3.getStatus()).isEqualTo("FAILED");
        assertThat(failed3.getErrorCode()).isEqualTo("MCP_RESULT_TOO_LARGE");
        List<Map<String, Object>> logs3 = jdbc.queryForList(
                "SELECT status, error_code FROM tool_call_log WHERE task_id = ?", task3);
        assertThat(logs3).hasSize(1);
        assertThat(logs3.get(0).get("status")).isEqualTo("FAILED");
        assertThat(logs3.get(0).get("error_code")).isEqualTo("MCP_RESULT_TOO_LARGE");
    }

    @Test
    void b08LargeContentTruncationBetween64KAnd256K() throws Exception {
        DemoSetup demo = setupDemoServer("v10b-trunc");
        bindTools(List.of(demo.paymentToolId()));

        demoPost("/_test/faults", Map.of("largeContentBytes", 80000));
        long taskId = createTask("v10b-b08-trunc", "Check large channel report.");
        scriptLlm(new ArrayList<>(), turn -> switch (turn) {
            case 0 -> callTool(demo.paymentCode(), "{\"channelCode\":\"ALIPAY\"}");
            case 1 -> FINISH;
            default -> "Channel status retrieved with truncated diagnostic payload [S1].";
        });
        runner.run(taskId);

        AgentTask done = taskQuery.findById(taskId);
        assertThat(done.getStatus()).isEqualTo("COMPLETED");
        assertThat(done.getToolCallsUsed()).isEqualTo(1);

        Map<String, Object> log = jdbc.queryForMap(
                "SELECT status, result::text AS result FROM tool_call_log WHERE task_id = ?", taskId);
        assertThat(log.get("status")).isEqualTo("SUCCESS");
        JsonNode payload = json.readTree((String) log.get("result"));
        JsonNode resultData = payload.path("data");
        assertThat(resultData.path("truncated").asBoolean()).isTrue();
        assertThat(resultData.path("originalBytes").asInt()).isGreaterThan(70000);
        String excerpt = resultData.path("excerpt").asText();
        assertThat(excerpt).isNotBlank();
        assertThat(excerpt.getBytes(java.nio.charset.StandardCharsets.UTF_8).length)
                .isLessThanOrEqualTo(8192);

        JsonNode trace = data(get(userToken, "/api/v1/tasks/" + taskId + "/trace"), 200);
        JsonNode episode = data(get(userToken, "/api/v1/tasks/" + taskId + "/episode"), 200);
        assertThat(episode.path("completeness").path("status").asText()).isEqualTo("COMPLETE");
        assertThat(episode.path("completeness").path("missingSources")).isEmpty();
        assertThat(trace.toString()).doesNotContain(SECRET, SECRET_REF, endpoint(),
                "127.0.0.1:" + demoPort);
        assertThat(episode.toString()).doesNotContain(SECRET, SECRET_REF, endpoint(),
                "127.0.0.1:" + demoPort);
    }

    @Test
    void b09CombinedTimeoutCancellationAndLateResultIsolation() throws Exception {
        DemoSetup demo = setupDemoServer("v10b-timeout");
        bindTools(List.of(demo.paymentToolId()));

        data(put(adminToken, "/api/v1/mcp-servers/" + demo.serverId(), Map.of(
                "name", "Server v10b-timeout",
                "description", "V1.0-B timeout fixture",
                "endpointUrl", endpoint(),
                "authType", "BEARER_TOKEN",
                "secretRef", SECRET_REF,
                "timeoutMs", 500,
                "maxTools", 32)), 200);
        demoPost("/_test/faults", Map.of("delayMs", 2500));
        long task1 = createTask("v10b-b09-timeout", "Check slow channel.");
        scriptLlm(new ArrayList<>(),
                turn -> callTool(demo.paymentCode(), "{\"channelCode\":\"ALIPAY\"}"));

        long startedNanos = System.nanoTime();
        runner.run(task1);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedNanos);
        assertThat(elapsedMs).isLessThan(2200);

        AgentTask failed1 = taskQuery.findById(task1);
        assertThat(failed1.getStatus()).isEqualTo("FAILED");
        assertThat(failed1.getErrorCode()).isEqualTo("TOOL_TIMEOUT");
        List<Map<String, Object>> logs1 = jdbc.queryForList(
                "SELECT status, error_code FROM tool_call_log WHERE task_id = ?", task1);
        assertThat(logs1).hasSize(1);
        assertThat(logs1.get(0).get("status")).isEqualTo("FAILED");
        assertThat(logs1.get(0).get("error_code")).isEqualTo("TOOL_TIMEOUT");

        Awaitility.await().atMost(Duration.ofSeconds(6)).until(() ->
                externalCalls.availablePermits() == externalCalls.capacity()
                        && externalCalls.activeWorkCount() == 0);

        AgentTask afterWorker1 = taskQuery.findById(task1);
        assertThat(afterWorker1.getStatus()).isEqualTo("FAILED");
        List<Map<String, Object>> logs1After = jdbc.queryForList(
                "SELECT status, error_code FROM tool_call_log WHERE task_id = ?", task1);
        assertThat(logs1After).hasSize(1);
        assertThat(logs1After.get(0).get("status")).isEqualTo("FAILED");
        assertThat(logs1After.get(0).get("error_code")).isEqualTo("TOOL_TIMEOUT");

        data(put(adminToken, "/api/v1/mcp-servers/" + demo.serverId(), Map.of(
                "name", "Server v10b-timeout",
                "description", "V1.0-B timeout fixture",
                "endpointUrl", endpoint(),
                "authType", "BEARER_TOKEN",
                "secretRef", SECRET_REF,
                "timeoutMs", 5000,
                "maxTools", 32)), 200);
        demoPost("/_test/faults", Map.of("delayMs", 2500));
        long task2 = createTask("v10b-b09-cancel", "Check slow channel then cancel.");
        scriptLlm(new ArrayList<>(),
                turn -> callTool(demo.paymentCode(), "{\"channelCode\":\"ALIPAY\"}"));

        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> future = pool.submit(() -> runner.run(task2));
            Awaitility.await().atMost(Duration.ofSeconds(5)).until(() -> jdbc.queryForObject(
                    "SELECT count(*) FROM tool_call_log WHERE task_id = ? AND status = 'RUNNING'",
                    Integer.class, task2) == 1);
            data(post(userToken, "/api/v1/tasks/" + task2 + "/cancel", Map.of()), 200);
            future.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        AgentTask cancelled2 = taskQuery.findById(task2);
        assertThat(cancelled2.getStatus()).isEqualTo("CANCELLED");
        List<Map<String, Object>> logs2 = jdbc.queryForList(
                "SELECT status FROM tool_call_log WHERE task_id = ?", task2);
        assertThat(logs2).hasSize(1);
        assertThat(logs2.get(0).get("status")).isEqualTo("FAILED");

        Awaitility.await().atMost(Duration.ofSeconds(6)).until(() ->
                externalCalls.availablePermits() == externalCalls.capacity()
                        && externalCalls.activeWorkCount() == 0);

        AgentTask afterWorker2 = taskQuery.findById(task2);
        assertThat(afterWorker2.getStatus()).isEqualTo("CANCELLED");
        List<Map<String, Object>> logs2After = jdbc.queryForList(
                "SELECT status FROM tool_call_log WHERE task_id = ?", task2);
        assertThat(logs2After).hasSize(1);
        assertThat(logs2After.get(0).get("status")).isEqualTo("FAILED");
    }

    static Path resolveRepoRoot() {
        Path current = Paths.get(System.getProperty("user.dir")).toAbsolutePath().normalize();
        while (current != null) {
            if (Files.isRegularFile(current.resolve("demo-mcp-server/server.py"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("Cannot locate repository root from " + System.getProperty("user.dir"));
    }

    static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        }
    }

    static void waitForHealth() throws Exception {
        URI health = URI.create("http://127.0.0.1:" + demoPort + "/health");
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        Exception lastFailure = null;
        while (System.nanoTime() < deadline) {
            try {
                HttpResponse<Void> response = DEMO_HTTP.send(
                        HttpRequest.newBuilder(health).timeout(Duration.ofMillis(500)).GET().build(),
                        HttpResponse.BodyHandlers.discarding());
                if (response.statusCode() == 200) {
                    return;
                }
            } catch (Exception exception) {
                lastFailure = exception;
            }
            Thread.sleep(100);
        }
        throw new IllegalStateException("demo-mcp-server did not become healthy on port " + demoPort, lastFailure);
    }

    static void demoPost(String path, Object body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + demoPort + path))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(FAULT_JSON.writeValueAsString(body)))
                .build();
        HttpResponse<Void> response = DEMO_HTTP.send(request, HttpResponse.BodyHandlers.discarding());
        assertThat(response.statusCode()).as("demo fault control " + path).isEqualTo(200);
    }

    String token(long userId) {
        AppUser user = new AppUser();
        user.setId(userId);
        return jwt.issueAccessToken(user).value();
    }

    String endpoint() {
        return "http://127.0.0.1:" + demoPort + "/mcp";
    }

    Map<String, Object> serverBody(String code, String url, String authType, String secretRef) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("serverCode", code);
        body.put("name", "Server " + code);
        body.put("description", "V1.0-B fixture " + code);
        body.put("transportType", "STREAMABLE_HTTP");
        body.put("endpointUrl", url);
        body.put("authType", authType);
        if (secretRef != null) {
            body.put("secretRef", secretRef);
        }
        body.put("timeoutMs", 5000);
        body.put("maxTools", 32);
        return body;
    }

    JsonNode register(String code, String url, String authType, String secretRef) {
        return data(post(adminToken, "/api/v1/mcp-servers",
                serverBody(code, url, authType, secretRef)), 201);
    }

    JsonNode sync(long serverId) {
        return data(post(adminToken, "/api/v1/mcp-servers/" + serverId + "/sync", Map.of()), 200);
    }

    long toolId(long serverId, String remoteToolName) {
        return jdbc.queryForObject("""
                SELECT id FROM tool_definition
                WHERE mcp_server_id = ? AND type = 'MCP' AND deleted_at IS NULL
                  AND config ->> 'remoteToolName' = ?
                """, Long.class, serverId, remoteToolName);
    }

    static JsonNode findTool(JsonNode tools, long toolId) {
        for (JsonNode tool : tools) {
            if (String.valueOf(toolId).equals(tool.path("id").asText())) {
                return tool;
            }
        }
        return null;
    }

    ResponseEntity<JsonNode> get(String token, String path) {
        return http.exchange(path, HttpMethod.GET, new HttpEntity<>(headers(token)), JsonNode.class);
    }

    ResponseEntity<JsonNode> post(String token, String path, Object body) {
        return http.exchange(path, HttpMethod.POST, new HttpEntity<>(body, headers(token)), JsonNode.class);
    }

    ResponseEntity<JsonNode> put(String token, String path, Object body) {
        return http.exchange(path, HttpMethod.PUT, new HttpEntity<>(body, headers(token)), JsonNode.class);
    }

    HttpHeaders headers(String token) {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.setBearerAuth(token);
        return headers;
    }

    JsonNode data(ResponseEntity<JsonNode> response, int... status) {
        assertThat(response.getStatusCode().value())
                .as(String.valueOf(response.getBody()))
                .isIn(Arrays.stream(status).boxed().toList());
        return response.getBody().path("data");
    }

    void error(ResponseEntity<JsonNode> response, int status, String code) {
        assertThat(response.getStatusCode().value())
                .as(String.valueOf(response.getBody()))
                .isEqualTo(status);
        assertThat(response.getBody().path("code").asText()).isEqualTo(code);
    }
}
