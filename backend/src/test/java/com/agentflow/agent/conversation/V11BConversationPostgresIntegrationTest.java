package com.agentflow.agent.conversation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

import com.agentflow.agent.task.dispatch.TaskDispatcher;
import com.agentflow.agent.task.execution.TaskRunner;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Real disposable PostgreSQL 18 integration tests for V1.1-B lightweight multi-turn conversations. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@EnabledIfSystemProperty(named = "agentflow.postgres.integration", matches = "true")
class V11BConversationPostgresIntegrationTest {

    static final long OWNER_ID = 8601L;
    static final long OTHER_USER_ID = 8602L;
    static final long OWNER_KB_ID = 8604L;
    static final long OWNER_DOC_ID = 8605L;
    static final long OWNER_CHUNK_ID = 8606L;
    static final long OTHER_KB_ID = 8614L;
    static final long OTHER_DOC_ID = 8615L;
    static final long OTHER_CHUNK_ID = 8616L;
    static final long ORDER_TOOL = 270000000000000001L;
    static final String CHUNK_CONTENT =
            "When payment fails, verify order status via order_query using the user's orderNo before concluding.";
    static final String OWNER_VECTOR_ID = "86000000-0000-0000-0000-000000000006";
    static final String OTHER_VECTOR_ID = "86000000-0000-0000-0000-000000000016";

    @Autowired TestRestTemplate http;
    @Autowired JdbcTemplate jdbc;
    @Autowired JwtService jwt;
    @Autowired ObjectMapper json;
    @Autowired TaskRunner runner;

    @MockBean TaskDispatcher dispatcher;
    @MockBean LlmGateway llm;
    @MockBean EmbeddingGateway embeddings;
    @MockBean VectorStoreGateway vectors;

    String ownerToken;
    String otherToken;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> System.getProperty("agentflow.postgres.url"));
        registry.add("spring.datasource.username", () -> System.getProperty("agentflow.postgres.user"));
        registry.add("spring.datasource.password", () -> System.getProperty("agentflow.postgres.password", ""));
        registry.add("spring.datasource.hikari.maximum-pool-size", () -> "16");
        registry.add("agentflow.security.jwt.secret-base64", () -> "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=");
        registry.add("agentflow.task.execution.mode", () -> "engine");
        registry.add("agentflow.task.execution.max-conversation-history-turns", () -> "2");
        registry.add("agentflow.task.execution.max-conversation-history-tokens", () -> "1024");
        registry.add("mybatis-plus.configuration.log-impl", () -> "org.apache.ibatis.logging.nologging.NoLoggingImpl");
        registry.add("logging.level.com.agentflow", () -> "WARN");
    }

    @BeforeEach
    void resetDatabase() {
        jdbc.execute("""
                TRUNCATE TABLE rag_retrieval_hit, rag_retrieval_log, llm_call_log, tool_call_log,
                    agent_step, agent_task_event, agent_task, agent_conversation, agent_config_version,
                    agent_knowledge_binding, agent_tool_binding, agent_app,
                    knowledge_chunk, knowledge_document, knowledge_base
                CASCADE
                """);
        jdbc.update("DELETE FROM app_user WHERE id IN (?, ?)", OWNER_ID, OTHER_USER_ID);
        jdbc.update("""
                INSERT INTO app_user (id, username, email, password_hash, display_name, role, status, created_at, updated_at)
                VALUES (?, 'v11b_owner', 'v11b_owner@test.local', 'hash', 'V11B Owner', 'USER', 'ACTIVE', now(), now()),
                       (?, 'v11b_other', 'v11b_other@test.local', 'hash', 'V11B Other', 'USER', 'ACTIVE', now(), now())
                """, OWNER_ID, OTHER_USER_ID);
        seedKnowledge(OWNER_ID, OWNER_KB_ID, OWNER_DOC_ID, OWNER_CHUNK_ID, OWNER_VECTOR_ID, "v11b-owner-guide");
        seedKnowledge(OTHER_ID_SAFE(), OTHER_KB_ID, OTHER_DOC_ID, OTHER_CHUNK_ID, OTHER_VECTOR_ID, "v11b-other-guide");

        ownerToken = issueToken(OWNER_ID, "v11b_owner", "USER");
        otherToken = issueToken(OTHER_USER_ID, "v11b_other", "USER");
        reset(dispatcher, llm, embeddings, vectors);
        when(embeddings.embed(any())).thenReturn(new EmbeddingVector(Collections.nCopies(1024, 0.1f)));
        when(vectors.search(any())).thenReturn(List.of(new VectorSearchHit(
                OWNER_VECTOR_ID,
                OWNER_CHUNK_ID,
                0.92,
                ChunkVectorIdentityFactory.contentHash(CHUNK_CONTENT)
        )));
    }

    private long OTHER_ID_SAFE() {
        return OTHER_USER_ID;
    }

    @Test
    void shouldSupportTwoTurnClarificationLoopTraceEpisodeAndPostDeleteImmutability() throws Exception {
        String agentId = createBoundAgent(ownerToken, OWNER_KB_ID, "Payment Analyst");

        // Create conversation with default title
        JsonNode created = call("POST", "/api/v1/agents/" + agentId + "/conversations", ownerToken, null, Map.of(), 201);
        String conversationId = created.path("data").path("conversationId").asText();
        assertThat(created.path("data").path("title").asText()).isEqualTo("新会话");
        assertThat(created.path("data").path("status").asText()).isEqualTo("ACTIVE");
        assertThat(created.path("data").path("turnCount").asInt()).isEqualTo(0);

        List<String> capturedUserPayloads = Collections.synchronizedList(new ArrayList<>());
        when(llm.chat(any(LlmChatRequest.class))).thenAnswer(inv -> {
            LlmChatRequest req = inv.getArgument(0);
            String userPayload = req.messages().getLast().content();
            capturedUserPayloads.add(userPayload);
            JsonNode parsed = json.readTree(userPayload);
            if (parsed.has("answerPlan")) {
                if (parsed.path("observations").isArray() && !parsed.path("observations").isEmpty()) {
                    return new LlmChatResult(
                            "订单 order_1024 诊断结果：根据订单查询与知识库规则 [S1]，当前状态为支付失败，请核查渠道回调。",
                            "v11b-model", "stop", new LlmTokenUsage(120, 40, 160), "req-final-2", 10L
                    );
                }
                return new LlmChatResult(
                        "当前缺少订单号，无法定位支付失败原因 [S1]。请补充需要排查的订单号（例如 order_1024）。",
                        "v11b-model", "stop", new LlmTokenUsage(100, 30, 130), "req-final-1", 10L
                );
            }
            // Decision round
            boolean hasHistory = parsed.has("conversationHistory")
                    && parsed.path("conversationHistory").path("turns").size() == 1;
            boolean hasObs = parsed.path("observations").isArray() && !parsed.path("observations").isEmpty();
            if ("order_1024".equals(parsed.path("userTask").asText()) && hasHistory && !hasObs) {
                return new LlmChatResult(
                        "{\"type\":\"CALL_TOOL\",\"toolCode\":\"order_query\",\"arguments\":{\"orderNo\":\"order_1024\"},\"reason\":\"Query clarified order\"}",
                        "v11b-model", "stop", new LlmTokenUsage(110, 25, 135), "req-dec-2a", 10L
                );
            }
            return new LlmChatResult(
                    "{\"type\":\"FINISH\",\"answerPlan\":\"Respond based on current context and observations\"}",
                    "v11b-model", "stop", new LlmTokenUsage(90, 20, 110), "req-dec-finish", 10L
            );
        });

        // Turn 1 via POST /api/v1/agents/{agentId}/tasks with conversationId
        JsonNode turn1Resp = call(
                "POST",
                "/api/v1/agents/" + agentId + "/tasks",
                ownerToken,
                "v11b-clarify-turn1",
                Map.of("userInput", "帮我分析支付失败原因", "conversationId", conversationId),
                201
        );
        String turn1Id = turn1Resp.path("data").path("taskId").asText();
        assertThat(turn1Resp.path("data").path("conversation").path("conversationId").asText()).isEqualTo(conversationId);
        assertThat(turn1Resp.path("data").path("conversation").path("turnIndex").asInt()).isEqualTo(1);

        runner.run(Long.parseLong(turn1Id));

        // Verify conversation auto-titled from Turn 1
        JsonNode detailAfterTurn1 = call("GET", "/api/v1/conversations/" + conversationId, ownerToken, null, null, 200);
        assertThat(detailAfterTurn1.path("data").path("title").asText()).isEqualTo("帮我分析支付失败原因");
        assertThat(detailAfterTurn1.path("data").path("turnCount").asInt()).isEqualTo(1);
        assertThat(detailAfterTurn1.path("data").path("hasActiveTask").asBoolean()).isFalse();
        assertThat(detailAfterTurn1.path("data").path("turns")).hasSize(1);
        assertThat(detailAfterTurn1.path("data").path("turns").get(0).path("status").asText()).isEqualTo("COMPLETED");

        // Turn 2 via POST /api/v1/conversations/{conversationId}/tasks
        JsonNode turn2Resp = call(
                "POST",
                "/api/v1/conversations/" + conversationId + "/tasks",
                ownerToken,
                "v11b-clarify-turn2",
                Map.of("userInput", "order_1024"),
                201
        );
        String turn2Id = turn2Resp.path("data").path("taskId").asText();
        assertThat(turn2Resp.path("data").path("conversation").path("conversationId").asText()).isEqualTo(conversationId);
        assertThat(turn2Resp.path("data").path("conversation").path("turnIndex").asInt()).isEqualTo(2);

        runner.run(Long.parseLong(turn2Id));

        // Verify detail returns both turns in order
        JsonNode detailAfterTurn2 = call("GET", "/api/v1/conversations/" + conversationId, ownerToken, null, null, 200);
        assertThat(detailAfterTurn2.path("data").path("turnCount").asInt()).isEqualTo(2);
        assertThat(detailAfterTurn2.path("data").path("lastTaskId").asText()).isEqualTo(turn2Id);
        assertThat(detailAfterTurn2.path("data").path("turns")).hasSize(2);
        assertThat(detailAfterTurn2.path("data").path("turns").get(1).path("status").asText())
                .as("turn2=%s", detailAfterTurn2.path("data").path("turns").get(1))
                .isEqualTo("COMPLETED");
        assertThat(detailAfterTurn2.path("data").path("turns").get(1).path("finalAnswer").asText())
                .contains("order_1024", "[S1]");
        assertThat(detailAfterTurn2.path("data").path("turns").get(1).path("citations")).hasSize(1);

        // Verify Trace & Episode & effectiveConfigHash parity across turns
        JsonNode trace1 = call("GET", "/api/v1/tasks/" + turn1Id + "/trace", ownerToken, null, null, 200).path("data");
        JsonNode trace2 = call("GET", "/api/v1/tasks/" + turn2Id + "/trace", ownerToken, null, null, 200).path("data");
        assertThat(trace2.path("task").path("conversation").path("conversationId").asText()).isEqualTo(conversationId);
        assertThat(trace2.path("task").path("conversation").path("turnIndex").asInt()).isEqualTo(2);
        JsonNode convCtx2 = trace2.path("executionSnapshot").path("conversationContext");
        assertThat(convCtx2.path("conversationId").asText()).isEqualTo(conversationId);
        assertThat(convCtx2.path("turnIndex").asInt()).isEqualTo(2);
        assertThat(convCtx2.path("windowPolicyVersion").asText()).isEqualTo("conversation-window-v1");
        assertThat(convCtx2.path("omittedTurnCount").asInt()).isEqualTo(0);
        assertThat(convCtx2.path("historyTurns")).hasSize(1);
        assertThat(convCtx2.path("historyTurns").get(0).path("taskId").asText()).isEqualTo(turn1Id);
        assertThat(trace2.path("task").path("configuration").path("effectiveConfigHash").asText())
                .isEqualTo(trace1.path("task").path("configuration").path("effectiveConfigHash").asText());

        // Confirm Turn 2 executed order_query via ToolRuntime
        List<String> toolCodes = new ArrayList<>();
        for (JsonNode step : trace2.path("steps")) {
            for (JsonNode tc : step.path("toolCalls")) {
                toolCodes.add(tc.path("toolCode").asText());
            }
        }
        assertThat(toolCodes).containsExactly("order_query");

        JsonNode episodeBeforeDelete = call("GET", "/api/v1/tasks/" + turn2Id + "/episode", ownerToken, null, null, 200)
                .path("data");
        assertThat(episodeBeforeDelete.path("completeness").path("status").asText()).isEqualTo("COMPLETE");

        // Soft-delete conversation and verify historical task/trace/episode remain completely immutable & readable
        call("DELETE", "/api/v1/conversations/" + conversationId, ownerToken, null, null, 200);
        JsonNode deletedRead = call("GET", "/api/v1/conversations/" + conversationId, ownerToken, null, null, 404);
        assertThat(deletedRead.path("code").asText()).isEqualTo("CONVERSATION_NOT_FOUND");

        JsonNode traceAfterDelete = call("GET", "/api/v1/tasks/" + turn2Id + "/trace", ownerToken, null, null, 200).path("data");
        assertThat(traceAfterDelete).isEqualTo(trace2);
        JsonNode episodeAfterDelete = call("GET", "/api/v1/tasks/" + turn2Id + "/episode", ownerToken, null, null, 200)
                .path("data");
        assertThat(episodeAfterDelete.path("contentHash").asText())
                .isEqualTo(episodeBeforeDelete.path("contentHash").asText());
    }

    @Test
    void shouldEnforceOwnerIsolationAgentBindingArchiveGuardAndIdempotencyConflict() throws Exception {
        String agentA1 = createBoundAgent(ownerToken, OWNER_KB_ID, "Agent A1");
        String agentA2 = createBoundAgent(ownerToken, OWNER_KB_ID, "Agent A2");
        String agentOther = createBoundAgent(otherToken, OTHER_KB_ID, "Other Agent");

        String convId = call("POST", "/api/v1/agents/" + agentA1 + "/conversations", ownerToken, null, Map.of("title", "私有会话"), 201)
                .path("data").path("conversationId").asText();

        // Cross-owner operations -> 404 CONVERSATION_NOT_FOUND
        assertThat(call("GET", "/api/v1/conversations/" + convId, otherToken, null, null, 404)
                .path("code").asText()).isEqualTo("CONVERSATION_NOT_FOUND");
        assertThat(call("PATCH", "/api/v1/conversations/" + convId, otherToken, null, Map.of("title", "hijack"), 404)
                .path("code").asText()).isEqualTo("CONVERSATION_NOT_FOUND");
        assertThat(call("DELETE", "/api/v1/conversations/" + convId, otherToken, null, null, 404)
                .path("code").asText()).isEqualTo("CONVERSATION_NOT_FOUND");
        assertThat(call("POST", "/api/v1/conversations/" + convId + "/tasks", otherToken, "cross-owner-k1",
                Map.of("userInput", "probe"), 404).path("code").asText()).isEqualTo("CONVERSATION_NOT_FOUND");
        assertThat(call("POST", "/api/v1/agents/" + agentOther + "/tasks", otherToken, "cross-owner-k2",
                Map.of("userInput", "probe", "conversationId", convId), 404).path("code").asText())
                .isEqualTo("CONVERSATION_NOT_FOUND");

        // Same owner but different agent -> 404 CONVERSATION_NOT_FOUND
        assertThat(call("POST", "/api/v1/agents/" + agentA2 + "/tasks", ownerToken, "wrong-agent-k1",
                Map.of("userInput", "probe", "conversationId", convId), 404).path("code").asText())
                .isEqualTo("CONVERSATION_NOT_FOUND");

        // Archive conversation -> 409 CONVERSATION_ARCHIVED on task submission
        JsonNode archived = call("PATCH", "/api/v1/conversations/" + convId, ownerToken, null,
                Map.of("title", "已归档会话", "status", "ARCHIVED"), 200);
        assertThat(archived.path("data").path("status").asText()).isEqualTo("ARCHIVED");
        assertThat(archived.path("data").path("title").asText()).isEqualTo("已归档会话");

        assertThat(call("POST", "/api/v1/conversations/" + convId + "/tasks", ownerToken, "archived-k1",
                Map.of("userInput", "hello"), 409).path("code").asText()).isEqualTo("CONVERSATION_ARCHIVED");

        // Re-activate -> submission succeeds; test idempotency replay & conflict
        call("PATCH", "/api/v1/conversations/" + convId, ownerToken, null, Map.of("status", "ACTIVE"), 200);
        JsonNode first = call("POST", "/api/v1/agents/" + agentA1 + "/tasks", ownerToken, "idem-conv-key",
                Map.of("userInput", "first turn", "conversationId", convId), 201);
        JsonNode replay = call("POST", "/api/v1/agents/" + agentA1 + "/tasks", ownerToken, "idem-conv-key",
                Map.of("userInput", "first turn", "conversationId", convId), 200);
        assertThat(replay.path("data").path("taskId").asText()).isEqualTo(first.path("data").path("taskId").asText());

        // Same key without conversationId -> 409 TASK_IDEMPOTENCY_CONFLICT
        assertThat(call("POST", "/api/v1/agents/" + agentA1 + "/tasks", ownerToken, "idem-conv-key",
                Map.of("userInput", "first turn"), 409).path("code").asText()).isEqualTo("TASK_IDEMPOTENCY_CONFLICT");

        // Same key with different conversationId -> 409 TASK_IDEMPOTENCY_CONFLICT
        String convId2 = call("POST", "/api/v1/agents/" + agentA1 + "/conversations", ownerToken, null, Map.of(), 201)
                .path("data").path("conversationId").asText();
        assertThat(call("POST", "/api/v1/agents/" + agentA1 + "/tasks", ownerToken, "idem-conv-key",
                Map.of("userInput", "first turn", "conversationId", convId2), 409).path("code").asText())
                .isEqualTo("TASK_IDEMPOTENCY_CONFLICT");
    }

    @Test
    void shouldEnforceSerialActiveTaskConstraintUnderSequentialConcurrentAndDirectDbInsert() throws Exception {
        String agentId = createBoundAgent(ownerToken, OWNER_KB_ID, "Serial Guard Agent");
        String convId = call("POST", "/api/v1/agents/" + agentId + "/conversations", ownerToken, null, Map.of(), 201)
                .path("data").path("conversationId").asText();

        // Concurrent burst: 4 threads racing on the same conversation with distinct idempotency keys
        int threads = 4;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        List<Future<ResponseEntity<String>>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                final int idx = i;
                Callable<ResponseEntity<String>> task = () -> {
                    ready.countDown();
                    assertThat(start.await(5, TimeUnit.SECONDS)).isTrue();
                    return rawCall(
                            "POST",
                            "/api/v1/conversations/" + convId + "/tasks",
                            ownerToken,
                            "race-key-" + idx,
                            Map.of("userInput", "concurrent message " + idx)
                    );
                };
                futures.add(pool.submit(task));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();

            int createdCount = 0;
            int conflictCount = 0;
            String winningTaskId = null;
            for (Future<ResponseEntity<String>> future : futures) {
                ResponseEntity<String> resp = future.get(15, TimeUnit.SECONDS);
                JsonNode body = json.readTree(resp.getBody());
                if (resp.getStatusCode().value() == 201) {
                    createdCount++;
                    winningTaskId = body.path("data").path("taskId").asText();
                } else {
                    assertThat(resp.getStatusCode().value()).isEqualTo(409);
                    assertThat(body.path("code").asText()).isEqualTo("CONVERSATION_TASK_IN_PROGRESS");
                    conflictCount++;
                }
            }
            assertThat(createdCount).isEqualTo(1);
            assertThat(conflictCount).isEqualTo(threads - 1);
            assertThat(winningTaskId).isNotBlank();

            // Sequential follow-up while Turn 1 is still QUEUED -> 409 CONVERSATION_TASK_IN_PROGRESS
            JsonNode sequentialConflict = call(
                    "POST",
                    "/api/v1/conversations/" + convId + "/tasks",
                    ownerToken,
                    "seq-conflict-key",
                    Map.of("userInput", "follow up too early"),
                    409
            );
            assertThat(sequentialConflict.path("code").asText()).isEqualTo("CONVERSATION_TASK_IN_PROGRESS");

            // Direct DB insert bypassing service lock must still be rejected by uk_agent_task_conversation_active
            long convLong = Long.parseLong(convId);
            long agentLong = Long.parseLong(agentId);
            assertThatThrownBy(() -> jdbc.update("""
                    INSERT INTO agent_task (
                        id, user_id, agent_id, conversation_id, turn_index,
                        client_request_id, request_fingerprint, status, user_input, execution_snapshot,
                        max_decision_turns, max_tool_calls, max_total_tokens, reserved_final_tokens,
                        decision_turns_used, tool_calls_used, input_tokens, output_tokens, total_tokens,
                        token_usage_quality, citations, last_event_sequence, created_at, updated_at, version
                    ) VALUES (
                        999888777111, ?, ?, ?, 2,
                        'direct-db-active-collision', repeat('a', 64), 'QUEUED', 'direct', '{}'::jsonb,
                        6, 4, 8000, 2000, 0, 0, 0, 0, 0,
                        'UNKNOWN', '[]'::jsonb, 0, now(), now(), 0
                    )
                    """, OWNER_ID, agentLong, convLong))
                    .isInstanceOf(DataIntegrityViolationException.class)
                    .hasMessageContaining("uk_agent_task_conversation_active");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void shouldExcludeFailedAndCancelledTurnsAndApplySlidingWindowAndRedaction() throws Exception {
        String agentId = createBoundAgent(ownerToken, OWNER_KB_ID, "Window Agent");
        String convId = call("POST", "/api/v1/agents/" + agentId + "/conversations", ownerToken, null, Map.of(), 201)
                .path("data").path("conversationId").asText();

        // Turn 1: COMPLETED (will be evicted by max-conversation-history-turns=2)
        stubSimpleCompletion("Answer 1");
        String t1 = createAndRun(convId, "win-k1", "Question 1");
        assertCompleted(t1);

        // Turn 2: FAILED (must never enter conversationContext)
        when(llm.chat(any(LlmChatRequest.class))).thenReturn(new LlmChatResult(
                "not valid json at all", "v11b-model", "stop", new LlmTokenUsage(50, 10, 60), "req-bad", 5L
        ));
        String t2 = createAndRun(convId, "win-k2", "Question 2 that fails");
        assertThat(call("GET", "/api/v1/tasks/" + t2, ownerToken, null, null, 200)
                .path("data").path("status").asText()).isEqualTo("FAILED");

        // Turn 3: CANCELLED while QUEUED (must never enter conversationContext)
        JsonNode t3Created = call("POST", "/api/v1/conversations/" + convId + "/tasks", ownerToken, "win-k3",
                Map.of("userInput", "Question 3 cancelled"), 201);
        String t3 = t3Created.path("data").path("taskId").asText();
        call("POST", "/api/v1/tasks/" + t3 + "/cancel", ownerToken, null, null, 200);

        // Turn 4: COMPLETED with credentials & hidden thinking tag
        stubSimpleCompletion("<think>secret thought</think>Answer 4 Bearer my-leak-token");
        String t4 = createAndRun(convId, "win-k4", "Question 4 api_key=raw-secret-99");
        assertCompleted(t4);

        // Turn 5: COMPLETED
        stubSimpleCompletion("Answer 5");
        String t5 = createAndRun(convId, "win-k5", "Question 5");
        assertCompleted(t5);

        // Turn 6: should see ONLY Turn 4 and Turn 5 (maxHistoryTurns=2), omitting Turn 1 (omittedTurnCount=1),
        // excluding Turn 2 (FAILED) and Turn 3 (CANCELLED), and redacting Turn 4 secrets/thinking.
        stubSimpleCompletion("Answer 6");
        String t6 = createAndRun(convId, "win-k6", "Question 6");
        assertCompleted(t6);

        JsonNode trace6 = call("GET", "/api/v1/tasks/" + t6 + "/trace", ownerToken, null, null, 200).path("data");
        JsonNode ctx6 = trace6.path("executionSnapshot").path("conversationContext");
        assertThat(ctx6.path("turnIndex").asInt()).isEqualTo(6);
        assertThat(ctx6.path("maxHistoryTurns").asInt()).isEqualTo(2);
        assertThat(ctx6.path("omittedTurnCount").asInt()).isEqualTo(1);
        assertThat(ctx6.path("historyTurns")).hasSize(2);
        assertThat(ctx6.path("historyTurns").get(0).path("taskId").asText()).isEqualTo(t4);
        assertThat(ctx6.path("historyTurns").get(0).path("turnIndex").asInt()).isEqualTo(4);
        assertThat(ctx6.path("historyTurns").get(1).path("taskId").asText()).isEqualTo(t5);
        assertThat(ctx6.path("historyTurns").get(1).path("turnIndex").asInt()).isEqualTo(5);
        assertThat(ctx6.toString()).doesNotContain("Question 1", "Question 2", "Question 3",
                "secret thought", "my-leak-token", "raw-secret-99");
        assertThat(t1).isNotBlank();
    }

    private void stubSimpleCompletion(String finalAnswer) {
        when(llm.chat(any(LlmChatRequest.class))).thenAnswer(inv -> {
            LlmChatRequest req = inv.getArgument(0);
            JsonNode parsed = json.readTree(req.messages().getLast().content());
            if (parsed.has("answerPlan")) {
                return new LlmChatResult(
                        finalAnswer, "v11b-model", "stop", new LlmTokenUsage(80, 20, 100), "req-final", 5L
                );
            }
            return new LlmChatResult(
                    "{\"type\":\"FINISH\",\"answerPlan\":\"Direct response\"}",
                    "v11b-model", "stop", new LlmTokenUsage(60, 15, 75), "req-dec", 5L
            );
        });
    }

    private String createAndRun(String conversationId, String key, String userInput) throws Exception {
        JsonNode created = call("POST", "/api/v1/conversations/" + conversationId + "/tasks", ownerToken, key,
                Map.of("userInput", userInput), 201);
        String taskId = created.path("data").path("taskId").asText();
        runner.run(Long.parseLong(taskId));
        return taskId;
    }

    private void assertCompleted(String taskId) throws Exception {
        JsonNode task = call("GET", "/api/v1/tasks/" + taskId, ownerToken, null, null, 200).path("data");
        assertThat(task.path("status").asText()).as("task=%s", task).isEqualTo("COMPLETED");
    }

    private String createBoundAgent(String token, long kbId, String name) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", name);
        body.put("description", "V1.1-B integration agent");
        body.put("systemPrompt", "You are a payment failure diagnostic assistant.");
        body.put("modelProvider", "openai-compatible");
        body.put("modelName", "v11b-model");
        body.put("temperature", 0.2);
        body.put("topP", 0.8);
        body.put("maxSteps", 6);
        body.put("maxToolCalls", 4);
        body.put("maxTokens", 16000);
        body.put("timeoutSeconds", 120);
        String agentId = call("POST", "/api/v1/agents", token, null, body, 201)
                .path("data").path("id").asText();
        call("PUT", "/api/v1/agents/" + agentId + "/knowledge-bases", token, null,
                Map.of("knowledgeBaseIds", List.of(Long.toString(kbId))), 200);
        call("PUT", "/api/v1/agents/" + agentId + "/tools", token, null,
                Map.of("toolIds", List.of(Long.toString(ORDER_TOOL))), 200);
        return agentId;
    }

    private void seedKnowledge(long userId, long kbId, long docId, long chunkId, String vectorId, String storageKey) {
        jdbc.update("INSERT INTO knowledge_base (id, user_id, name) VALUES (?, ?, 'Payment KB')", kbId, userId);
        jdbc.update("""
                INSERT INTO knowledge_document (id, user_id, knowledge_base_id, file_name, file_type,
                    mime_type, file_size, storage_bucket, storage_object_key, parse_status, vector_generation)
                VALUES (?, ?, ?, 'guide.md', 'MD', 'text/markdown', 100, 'test', ?, 'COMPLETED', 1)
                """, docId, userId, kbId, storageKey);
        jdbc.update("""
                INSERT INTO knowledge_chunk (id, user_id, knowledge_base_id, document_id, chunk_index,
                    content, char_count, token_count, vectorization_status, content_hash, vector_id,
                    vector_generation, chunk_strategy_version)
                VALUES (?, ?, ?, ?, 0, ?, ?, 16, 'COMPLETED', ?, ?, 1, 'structured-token-v1')
                """, chunkId, userId, kbId, docId, CHUNK_CONTENT, CHUNK_CONTENT.length(),
                ChunkVectorIdentityFactory.contentHash(CHUNK_CONTENT), vectorId);
    }

    private String issueToken(long userId, String username, String role) {
        AppUser user = new AppUser();
        user.setId(userId);
        user.setUsername(username);
        user.setRole(role);
        return jwt.issueAccessToken(user).value();
    }

    private JsonNode call(String method, String path, String token, String idempotencyKey, Object body, int expectedStatus)
            throws Exception {
        ResponseEntity<String> resp = rawCall(method, path, token, idempotencyKey, body);
        assertThat(resp.getStatusCode().value())
                .as("%s %s -> %s", method, path, resp.getBody())
                .isEqualTo(expectedStatus);
        return json.readTree(resp.getBody());
    }

    private ResponseEntity<String> rawCall(String method, String path, String token, String idempotencyKey, Object body)
            throws Exception {
        HttpHeaders headers = new HttpHeaders();
        if (token != null) {
            headers.setBearerAuth(token);
        }
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        String payload = null;
        if (body != null) {
            headers.setContentType(MediaType.APPLICATION_JSON);
            payload = json.writeValueAsString(body);
        }
        return http.exchange(path, HttpMethod.valueOf(method), new HttpEntity<>(payload, headers), String.class);
    }
}
