package com.agentflow.agent.approval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

import com.agentflow.agent.approval.service.ApprovalExpirationSweeper;
import com.agentflow.agent.task.recovery.TaskRecoveryMapper;
import com.agentflow.agent.trace.TaskEpisodeQueryService;
import com.agentflow.agent.trace.TaskTraceQueryService;
import com.agentflow.agent.trace.dto.PublicTaskTraceResponse;
import com.agentflow.agent.trace.dto.TaskEpisodeResponse;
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
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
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
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Real PostgreSQL 18 + real HTTP/JWT + real bounded TaskDispatcher/TaskRunner integration acceptance for V1.2-B:
 * WAITING_APPROVAL suspension/resume, idempotent write tool execution, rejection convergence & repeat guard,
 * 4-way concurrency races, expiration sweeper, mid-approval tool disable/schema drift rejection,
 * conversation active lock coverage, and V0.2-A restart recovery compatibility.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@EnabledIfSystemProperty(named = "agentflow.postgres.integration", matches = "true")
class V12BApprovalPostgresIntegrationTest {
    private static final long OWNER_ID = 92201L;
    private static final long OTHER_ID = 92202L;
    private static final long ADMIN_ID = 92203L;
    private static final long KB_ID = 92204L;
    private static final long DOC_ID = 92205L;
    private static final long CHUNK_ID = 92206L;
    private static final long AGENT_ID = 92207L;
    private static final long ORDER_TOOL_ID = 270000000000000001L;
    private static final long TICKET_TOOL_ID = 300000000000000001L;
    private static final String CHUNK_CONTENT = "Order order_1024 failed due to E_PAY_TIMEOUT; escalate with payment issue ticket.";
    private static final String CHUNK_VECTOR_ID = "23232323-2323-4232-8232-232323232323";

    @Autowired private JdbcTemplate jdbc;
    @Autowired private TestRestTemplate http;
    @Autowired private JwtService jwtService;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private TaskTraceQueryService traceQueryService;
    @Autowired private TaskEpisodeQueryService episodeQueryService;
    @Autowired private ApprovalExpirationSweeper expirationSweeper;
    @Autowired private TaskRecoveryMapper recoveryMapper;

    @MockBean private LlmGateway llmGateway;
    @MockBean private EmbeddingGateway embeddingGateway;
    @MockBean private VectorStoreGateway vectorStoreGateway;

    private String ownerToken;
    private String otherToken;
    private String adminToken;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", () -> System.getProperty("agentflow.postgres.url"));
        r.add("spring.datasource.username", () -> System.getProperty("agentflow.postgres.user"));
        r.add("spring.datasource.password", () -> System.getProperty("agentflow.postgres.password", ""));
        r.add("spring.datasource.hikari.maximum-pool-size", () -> "12");
        r.add("mybatis-plus.configuration.log-impl", () -> "org.apache.ibatis.logging.nologging.NoLoggingImpl");
        r.add("logging.level.com.agentflow", () -> "WARN");
        r.add("agentflow.security.jwt.secret-base64", () -> "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=");
        // Keep sweeper interval long so explicit tests control expiry deterministically.
        r.add("agentflow.task.approval.expiration-sweep-interval-ms", () -> "60000");
        r.add("agentflow.task.approval.default-ttl-seconds", () -> "600");
    }

    @BeforeEach
    void setUp() {
        reset(llmGateway, embeddingGateway, vectorStoreGateway);
        jdbc.execute("""
                TRUNCATE TABLE demo_support_ticket, approval_request, policy_check_log, tool_call_log,
                rag_retrieval_hit, rag_retrieval_log, llm_call_log, agent_step, agent_task_event,
                agent_task, agent_conversation, agent_config_version, agent_tool_binding,
                agent_knowledge_binding, knowledge_document_reprocess_task,
                knowledge_document_deletion_task, knowledge_chunk, knowledge_document,
                knowledge_base, agent_app CASCADE
                """);
        jdbc.update("DELETE FROM app_user WHERE id IN (?, ?, ?)", OWNER_ID, OTHER_ID, ADMIN_ID);
        jdbc.update("""
                INSERT INTO app_user (id, username, email, password_hash, display_name, role, status) VALUES
                (?, 'v12b_owner', 'v12b_owner@example.test', 'hash', 'V12B Owner', 'USER', 'ACTIVE'),
                (?, 'v12b_other', 'v12b_other@example.test', 'hash', 'V12B Other', 'USER', 'ACTIVE'),
                (?, 'v12b_admin', 'v12b_admin@example.test', 'hash', 'V12B Admin', 'ADMIN', 'ACTIVE')
                """, OWNER_ID, OTHER_ID, ADMIN_ID);
        jdbc.update("""
                INSERT INTO knowledge_base (id, user_id, name, description, embedding_provider, embedding_model,
                    chunk_size, chunk_overlap, status)
                VALUES (?, ?, 'V12B KB', 'kb', 'dashscope', 'text-embedding-v4', 800, 120, 'ACTIVE')
                """, KB_ID, OWNER_ID);
        jdbc.update("""
                INSERT INTO knowledge_document (id, knowledge_base_id, user_id, file_name, file_type,
                    mime_type, file_size, storage_bucket, storage_object_key, parse_status, vector_generation)
                VALUES (?, ?, ?, 'pay.md', 'MD', 'text/markdown', 96, 'local-fs', 'v12b/pay.md', 'COMPLETED', 0)
                """, DOC_ID, KB_ID, OWNER_ID);
        jdbc.update("""
                INSERT INTO knowledge_chunk (id, document_id, knowledge_base_id, user_id, chunk_index,
                    content, token_count, char_count, content_hash, vector_id, vector_generation,
                    vectorization_status, chunk_strategy_version)
                VALUES (?, ?, ?, ?, 0, ?, 18, ?, ?, ?, 0, 'COMPLETED', 'structured-token-v1')
                """, CHUNK_ID, DOC_ID, KB_ID, OWNER_ID, CHUNK_CONTENT, CHUNK_CONTENT.length(),
                ChunkVectorIdentityFactory.contentHash(CHUNK_CONTENT), CHUNK_VECTOR_ID);
        jdbc.update("""
                INSERT INTO agent_app (id, user_id, name, system_prompt, model_provider, model_name,
                    temperature, top_p, max_steps, max_tool_calls, max_tokens, timeout_seconds, status)
                VALUES (?, ?, 'V12B Agent', 'Diagnose order issues and create tickets when needed.',
                    'openai-compatible', 'test-model', 0.2, 0.8, 6, 4, 24000, 120, 'ACTIVE')
                """, AGENT_ID, OWNER_ID);
        jdbc.update("""
                INSERT INTO agent_knowledge_binding (id, user_id, agent_id, knowledge_base_id, priority, created_at, updated_at)
                VALUES (92210, ?, ?, ?, 0, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """, OWNER_ID, AGENT_ID, KB_ID);
        jdbc.update("""
                INSERT INTO agent_tool_binding (id, user_id, agent_id, tool_id, enabled, priority, created_at, updated_at) VALUES
                (92211, ?, ?, ?, TRUE, 0, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP),
                (92212, ?, ?, ?, TRUE, 1, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """, OWNER_ID, AGENT_ID, ORDER_TOOL_ID, OWNER_ID, AGENT_ID, TICKET_TOOL_ID);

        List<Float> vector = new ArrayList<>(1024);
        vector.add(1.0f);
        for (int i = 1; i < 1024; i++) vector.add(0.0f);
        when(embeddingGateway.embed(any())).thenReturn(new EmbeddingVector(vector));
        when(vectorStoreGateway.search(any())).thenReturn(List.of(new VectorSearchHit(
                CHUNK_VECTOR_ID, CHUNK_ID, 0.93d, ChunkVectorIdentityFactory.contentHash(CHUNK_CONTENT)
        )));

        ownerToken = token(OWNER_ID, "v12b_owner", "USER");
        otherToken = token(OTHER_ID, "v12b_other", "USER");
        adminToken = token(ADMIN_ID, "v12b_admin", "ADMIN");
    }

    @Test
    void shouldSuspendApproveIdempotentlyCreateSingleTicketAndPreserveCompleteAudit() throws Exception {
        AtomicInteger llmCalls = new AtomicInteger();
        when(llmGateway.chat(any())).thenAnswer(inv -> switch (llmCalls.incrementAndGet()) {
            case 1 -> chat("{\"type\":\"CALL_TOOL\",\"toolCode\":\"order_query\",\"arguments\":{\"orderNo\":\"order_1024\"},\"reason\":\"check order\"}");
            case 2 -> chat("{\"type\":\"CALL_TOOL\",\"toolCode\":\"payment_issue_ticket_create\",\"arguments\":{\"orderNo\":\"order_1024\",\"issueType\":\"PAYMENT_TIMEOUT\",\"summary\":\"Order order_1024 timed out with E_PAY_TIMEOUT\"},\"reason\":\"create ticket\"}");
            case 3 -> chat("{\"type\":\"FINISH\",\"answerPlan\":\"report diagnosis and created ticket\"}");
            default -> chat("Diagnosis complete: order_1024 failed with E_PAY_TIMEOUT [S1], and support ticket has been created.");
        });

        long taskId = createTask("v12b-approve-1", "Diagnose order_1024 and create a payment support ticket.", null);
        JsonNode waitingTask = awaitStatus(taskId, "WAITING_APPROVAL");
        assertThat(waitingTask.path("phase").isMissingNode() || waitingTask.path("phase").isNull()).isTrue();
        assertThat(waitingTask.path("pendingApproval").path("toolCode").asText())
                .isEqualTo("payment_issue_ticket_create");
        assertThat(waitingTask.path("pendingApproval").path("sideEffectClass").asText())
                .isEqualTo("IDEMPOTENT_WRITE");
        String approvalId = waitingTask.path("pendingApproval").path("approvalId").asText();

        // V0.2-A recovery must NOT consider WAITING_APPROVAL as a crashed orphan!
        assertThat(recoveryMapper.hasCandidates()).isFalse();

        // Anti-enumeration: another USER gets 404; owner and ADMIN can read it.
        ResponseEntity<String> otherGet = request(HttpMethod.GET, "/api/v1/approvals/" + approvalId, otherToken, null, null);
        assertThat(otherGet.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND);
        assertThat(json(otherGet).path("code").asText()).isEqualTo("APPROVAL_NOT_FOUND");

        ResponseEntity<String> adminGet = request(HttpMethod.GET, "/api/v1/approvals/" + approvalId, adminToken, null, null);
        assertThat(adminGet.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(json(adminGet).path("data").path("resumeCheckpoint").isMissingNode()).isTrue();

        ResponseEntity<String> listResp = request(HttpMethod.GET, "/api/v1/approvals?status=PENDING", ownerToken, null, null);
        assertThat(listResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(json(listResp).path("data").path("items")).hasSize(1);

        // Approve once, then repeat approve to verify strict idempotency (zero duplicate tickets).
        ResponseEntity<String> firstApprove = request(
                HttpMethod.POST, "/api/v1/approvals/" + approvalId + "/approve", ownerToken,
                Map.of("comment", "Confirmed order_1024 timeout, proceed."), null
        );
        assertThat(firstApprove.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(json(firstApprove).path("data").path("status").asText()).isEqualTo("APPROVED");

        ResponseEntity<String> duplicateApprove = request(
                HttpMethod.POST, "/api/v1/approvals/" + approvalId + "/approve", ownerToken,
                Map.of("comment", "Second click"), null
        );
        assertThat(duplicateApprove.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(json(duplicateApprove).path("data").path("status").asText()).isEqualTo("APPROVED");
        assertThat(json(duplicateApprove).path("data").path("decisionComment").asText())
                .isEqualTo("Confirmed order_1024 timeout, proceed.");

        // Conflicting reject after approve must return 409 APPROVAL_ALREADY_DECIDED.
        ResponseEntity<String> conflictReject = request(
                HttpMethod.POST, "/api/v1/approvals/" + approvalId + "/reject", ownerToken, null, null
        );
        assertThat(conflictReject.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(json(conflictReject).path("code").asText()).isEqualTo("APPROVAL_ALREADY_DECIDED");

        JsonNode completed = awaitStatus(taskId, "COMPLETED");
        assertThat(completed.path("terminationReason").asText()).isEqualTo("ANSWERED");
        assertThat(completed.path("pendingApproval").isMissingNode() || completed.path("pendingApproval").isNull()).isTrue();
        assertThat(completed.path("toolCallsUsed").asInt()).isEqualTo(2);

        // Exactly 1 ticket persisted with task:{taskId}:step:{stepId} idempotency key.
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM demo_support_ticket WHERE task_id = ?", Integer.class, taskId
        )).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT idempotency_key FROM demo_support_ticket WHERE task_id = ?", String.class, taskId
        )).startsWith("task:" + taskId + ":step:");

        // Trace & Episode completeness
        PublicTaskTraceResponse trace = traceQueryService.findOwnedPublicTrace(OWNER_ID, taskId);
        assertThat(trace.policyChecks()).hasSize(2);
        assertThat(trace.approvals()).hasSize(1);
        assertThat(trace.approvals().getFirst().status()).isEqualTo("APPROVED");
        assertThat(trace.events().stream().map(e -> e.eventType()).toList())
                .contains("APPROVAL_REQUIRED", "APPROVAL_RESOLVED", "TASK_COMPLETED");

        TaskEpisodeResponse episode = episodeQueryService.findOwnedEpisode(OWNER_ID, taskId);
        assertThat(episode.completeness().path("status").asText()).isEqualTo("COMPLETE");
        assertThat(episode.completeness().path("counts").path("approvals").asLong()).isEqualTo(1L);
        assertThat(episode.completeness().path("counts").path("policyChecks").asLong()).isEqualTo(2L);
    }

    @Test
    void shouldConvergeCleanlyOnRejectionEvenWhenModelStubbornlyRetriesWriteTool() throws Exception {
        AtomicInteger llmCalls = new AtomicInteger();
        when(llmGateway.chat(any())).thenAnswer(inv -> switch (llmCalls.incrementAndGet()) {
            case 1 -> chat("{\"type\":\"CALL_TOOL\",\"toolCode\":\"payment_issue_ticket_create\",\"arguments\":{\"orderNo\":\"order_1024\",\"issueType\":\"REFUND_REQUEST\",\"summary\":\"Create refund ticket\"},\"reason\":\"create ticket\"}");
            // Stubborn model tries the rejected write action again! Engine must block repeat and force final answer.
            case 2 -> chat("{\"type\":\"CALL_TOOL\",\"toolCode\":\"payment_issue_ticket_create\",\"arguments\":{\"orderNo\":\"order_1024\",\"issueType\":\"REFUND_REQUEST\",\"summary\":\"Create refund ticket\"},\"reason\":\"retry ticket\"}");
            default -> chat("Based on available evidence [S1], order_1024 had E_PAY_TIMEOUT. No support ticket was created because approval was rejected.");
        });

        long taskId = createTask("v12b-reject-1", "Create a refund ticket for order_1024", null);
        JsonNode waitingTask = awaitStatus(taskId, "WAITING_APPROVAL");
        String approvalId = waitingTask.path("pendingApproval").path("approvalId").asText();

        ResponseEntity<String> rejectResp = request(
                HttpMethod.POST, "/api/v1/approvals/" + approvalId + "/reject", ownerToken,
                Map.of("comment", "Do not create ticket yet"), null
        );
        assertThat(rejectResp.getStatusCode()).isEqualTo(HttpStatus.OK);
        assertThat(json(rejectResp).path("data").path("status").asText()).isEqualTo("REJECTED");

        JsonNode completed = awaitStatus(taskId, "COMPLETED");
        assertThat(completed.path("finalAnswer").asText()).contains("rejected");
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM demo_support_ticket WHERE task_id = ?", Integer.class, taskId
        )).isZero();
        // Only ONE approval_request ever created (stubborn repeat was intercepted!).
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM approval_request WHERE task_id = ?", Integer.class, taskId
        )).isEqualTo(1);
        assertThat(jdbc.queryForObject(
                "SELECT status || ':' || error_code FROM tool_call_log WHERE task_id = ?", String.class, taskId
        )).isEqualTo("REJECTED:TOOL_APPROVAL_REJECTED");

        TaskEpisodeResponse episode = episodeQueryService.findOwnedEpisode(OWNER_ID, taskId);
        assertThat(episode.completeness().path("status").asText()).isEqualTo("COMPLETE");
    }

    @Test
    void shouldEnforceSingleWinnerAcrossConcurrentApproveRejectAndCancelRace() throws Exception {
        AtomicInteger llmCalls = new AtomicInteger();
        when(llmGateway.chat(any())).thenAnswer(inv -> switch (llmCalls.incrementAndGet()) {
            case 1 -> chat("{\"type\":\"CALL_TOOL\",\"toolCode\":\"payment_issue_ticket_create\",\"arguments\":{\"orderNo\":\"order_1024\",\"issueType\":\"PAYMENT_TIMEOUT\",\"summary\":\"Race test\"},\"reason\":\"create ticket\"}");
            case 2 -> chat("{\"type\":\"FINISH\",\"answerPlan\":\"done\"}");
            default -> chat("Race test finished cleanly [S1].");
        });

        long taskId = createTask("v12b-race-1", "Race approve vs reject vs cancel", null);
        JsonNode waiting = awaitStatus(taskId, "WAITING_APPROVAL");
        String approvalId = waiting.path("pendingApproval").path("approvalId").asText();

        ExecutorService pool = Executors.newFixedThreadPool(4);
        CyclicBarrier barrier = new CyclicBarrier(4);
        try {
            List<Callable<ResponseEntity<String>>> racers = List.of(
                    () -> { barrier.await(); return request(HttpMethod.POST, "/api/v1/approvals/" + approvalId + "/approve", ownerToken, Map.of("comment", "approve-1"), null); },
                    () -> { barrier.await(); return request(HttpMethod.POST, "/api/v1/approvals/" + approvalId + "/approve", ownerToken, Map.of("comment", "approve-2"), null); },
                    () -> { barrier.await(); return request(HttpMethod.POST, "/api/v1/approvals/" + approvalId + "/reject", ownerToken, Map.of("comment", "reject"), null); },
                    () -> { barrier.await(); return request(HttpMethod.POST, "/api/v1/tasks/" + taskId + "/cancel", ownerToken, null, null); }
            );
            List<Future<ResponseEntity<String>>> futures = pool.invokeAll(racers);
            for (Future<ResponseEntity<String>> f : futures) {
                ResponseEntity<String> resp = f.get();
                assertThat(resp.getStatusCode().value()).isIn(200, 409);
            }
        } finally {
            pool.shutdownNow();
        }

        JsonNode terminal = awaitTerminal(taskId);
        String finalApprovalStatus = jdbc.queryForObject(
                "SELECT status FROM approval_request WHERE id = ?", String.class, Long.valueOf(approvalId)
        );
        int ticketCount = jdbc.queryForObject(
                "SELECT count(*) FROM demo_support_ticket WHERE task_id = ?", Integer.class, taskId
        );
        if ("APPROVED".equals(finalApprovalStatus)) {
            assertThat(terminal.path("status").asText()).isIn("COMPLETED", "CANCELLED");
            assertThat(ticketCount).isLessThanOrEqualTo(1);
            if ("COMPLETED".equals(terminal.path("status").asText())) {
                assertThat(ticketCount).isEqualTo(1);
            }
        } else if ("REJECTED".equals(finalApprovalStatus)) {
            assertThat(ticketCount).isZero();
        } else {
            assertThat(finalApprovalStatus).isEqualTo("CANCELLED");
            assertThat(terminal.path("status").asText()).isEqualTo("CANCELLED");
            assertThat(ticketCount).isZero();
        }
        TaskEpisodeResponse episode = episodeQueryService.findOwnedEpisode(OWNER_ID, taskId);
        assertThat(episode.completeness().path("status").asText())
                .as("race winner=%s terminal=%s completeness=%s", finalApprovalStatus,
                        terminal.path("status").asText(), episode.completeness())
                .isEqualTo("COMPLETE");
        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM agent_step WHERE task_id = ? AND status = 'RUNNING'", Integer.class, taskId
        )).isZero();
    }

    @Test
    void shouldExpirePendingApprovalsViaSweeperAndLazyCheckAndEnforceConversationActiveLock() throws Exception {
        when(llmGateway.chat(any())).thenReturn(
                chat("{\"type\":\"CALL_TOOL\",\"toolCode\":\"payment_issue_ticket_create\",\"arguments\":{\"orderNo\":\"order_1024\",\"issueType\":\"PAYMENT_TIMEOUT\",\"summary\":\"Expire test\"},\"reason\":\"create ticket\"}")
        );

        // 1. Conversation active lock must block 2nd turn while turn 1 is WAITING_APPROVAL.
        ResponseEntity<String> convResp = request(
                HttpMethod.POST, "/api/v1/agents/" + AGENT_ID + "/conversations", ownerToken,
                Map.of("title", "Approval Lock Conv"), null
        );
        assertThat(convResp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        String conversationId = json(convResp).path("data").path("conversationId").asText();

        long task1 = createTask("v12b-exp-1", "First turn needs approval", conversationId);
        JsonNode waiting1 = awaitStatus(task1, "WAITING_APPROVAL");
        String approval1 = waiting1.path("pendingApproval").path("approvalId").asText();

        ResponseEntity<String> blockedTurn2 = request(
                HttpMethod.POST, "/api/v1/agents/" + AGENT_ID + "/tasks", ownerToken,
                Map.of("userInput", "Second turn while waiting", "conversationId", conversationId),
                "v12b-exp-blocked-turn2"
        );
        assertThat(blockedTurn2.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(json(blockedTurn2).path("code").asText()).isEqualTo("CONVERSATION_TASK_IN_PROGRESS");

        // 2. Lazy expiration on approve attempt when expires_at is in the past.
        jdbc.update("UPDATE approval_request SET expires_at = created_at + INTERVAL '1 millisecond' WHERE id = ?",
                Long.valueOf(approval1));
        Thread.sleep(20);
        ResponseEntity<String> lateApprove = request(
                HttpMethod.POST, "/api/v1/approvals/" + approval1 + "/approve", ownerToken, null, null
        );
        assertThat(lateApprove.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(json(lateApprove).path("code").asText()).isEqualTo("APPROVAL_EXPIRED");

        JsonNode timedOut1 = awaitStatus(task1, "TIMED_OUT");
        assertThat(timedOut1.path("terminationReason").asText()).isEqualTo("APPROVAL_EXPIRED");
        assertThat(episodeQueryService.findOwnedEpisode(OWNER_ID, task1).completeness().path("status").asText())
                .isEqualTo("COMPLETE");

        // 3. Background sweeper expiration.
        long task2 = createTask("v12b-exp-2", "Second task expires via sweeper", null);
        JsonNode waiting2 = awaitStatus(task2, "WAITING_APPROVAL");
        String approval2 = waiting2.path("pendingApproval").path("approvalId").asText();
        jdbc.update("UPDATE approval_request SET expires_at = created_at + INTERVAL '1 millisecond' WHERE id = ?",
                Long.valueOf(approval2));
        Thread.sleep(20);

        int swept = expirationSweeper.sweepExpiredApprovals();
        assertThat(swept).isEqualTo(1);
        JsonNode timedOut2 = awaitStatus(task2, "TIMED_OUT");
        assertThat(timedOut2.path("terminationReason").asText()).isEqualTo("APPROVAL_EXPIRED");
        assertThat(episodeQueryService.findOwnedEpisode(OWNER_ID, task2).completeness().path("status").asText())
                .isEqualTo("COMPLETE");
    }

    @Test
    void shouldRejectResumedExecutionIfToolWasDisabledDuringApprovalWindow() throws Exception {
        when(llmGateway.chat(any())).thenReturn(
                chat("{\"type\":\"CALL_TOOL\",\"toolCode\":\"payment_issue_ticket_create\",\"arguments\":{\"orderNo\":\"order_1024\",\"issueType\":\"PAYMENT_TIMEOUT\",\"summary\":\"Disabled mid-approval\"},\"reason\":\"create ticket\"}")
        );

        long taskId = createTask("v12b-disable-1", "Test mid-approval tool disable", null);
        JsonNode waiting = awaitStatus(taskId, "WAITING_APPROVAL");
        String approvalId = waiting.path("pendingApproval").path("approvalId").asText();

        try {
            // Emergency-disable the write tool while awaiting human approval.
            jdbc.update("UPDATE tool_definition SET status = 'DISABLED' WHERE id = ?", TICKET_TOOL_ID);
            ResponseEntity<String> approveResp = request(
                    HttpMethod.POST, "/api/v1/approvals/" + approvalId + "/approve", ownerToken, null, null
            );
            assertThat(approveResp.getStatusCode()).isEqualTo(HttpStatus.OK);

            JsonNode failed = awaitStatus(taskId, "FAILED");
            assertThat(failed.path("errorCode").asText()).isEqualTo("TOOL_NOT_FOUND");
            assertThat(jdbc.queryForObject(
                    "SELECT count(*) FROM demo_support_ticket WHERE task_id = ?", Integer.class, taskId
            )).isZero();
        } finally {
            jdbc.update("UPDATE tool_definition SET status = 'ACTIVE' WHERE id = ?", TICKET_TOOL_ID);
        }
    }

    private long createTask(String key, String input, String conversationId) throws Exception {
        Map<String, Object> body = conversationId == null
                ? Map.of("userInput", input)
                : Map.of("userInput", input, "conversationId", conversationId);
        ResponseEntity<String> resp = request(
                HttpMethod.POST, "/api/v1/agents/" + AGENT_ID + "/tasks", ownerToken, body, key
        );
        assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        return Long.parseLong(json(resp).path("data").path("taskId").asText());
    }

    private JsonNode awaitStatus(long taskId, String expectedStatus) throws Exception {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(15));
        while (Instant.now().isBefore(deadline)) {
            ResponseEntity<String> resp = request(HttpMethod.GET, "/api/v1/tasks/" + taskId, ownerToken, null, null);
            assertThat(resp.getStatusCode()).isEqualTo(HttpStatus.OK);
            JsonNode data = json(resp).path("data");
            if (expectedStatus.equals(data.path("status").asText())) {
                return data;
            }
            Thread.sleep(50);
        }
        ResponseEntity<String> last = request(HttpMethod.GET, "/api/v1/tasks/" + taskId, ownerToken, null, null);
        throw new AssertionError("Timed out waiting for status " + expectedStatus + "; last=" + last.getBody());
    }

    private JsonNode awaitTerminal(long taskId) throws Exception {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(15));
        while (Instant.now().isBefore(deadline)) {
            ResponseEntity<String> resp = request(HttpMethod.GET, "/api/v1/tasks/" + taskId, ownerToken, null, null);
            JsonNode data = json(resp).path("data");
            String status = data.path("status").asText();
            if (List.of("COMPLETED", "FAILED", "CANCELLED", "TIMED_OUT").contains(status)) {
                return data;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("Timed out waiting for terminal status on task " + taskId);
    }

    private ResponseEntity<String> request(
            HttpMethod method, String path, String bearer, Object body, String idempotencyKey
    ) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(bearer);
        if (idempotencyKey != null) {
            headers.set("Idempotency-Key", idempotencyKey);
        }
        if (body != null) {
            headers.setContentType(MediaType.APPLICATION_JSON);
        }
        return http.exchange(path, method, new HttpEntity<>(body, headers), String.class);
    }

    private JsonNode json(ResponseEntity<String> response) throws Exception {
        return objectMapper.readTree(response.getBody());
    }

    private String token(long id, String username, String role) {
        AppUser user = new AppUser();
        user.setId(id);
        user.setUsername(username);
        user.setRole(role);
        user.setDisplayName(username);
        return jwtService.issueAccessToken(user).value();
    }

    private static LlmChatResult chat(String content) {
        return new LlmChatResult(content, "test-model", "stop", new LlmTokenUsage(60, 25, 85), "req", 10L);
    }
}
