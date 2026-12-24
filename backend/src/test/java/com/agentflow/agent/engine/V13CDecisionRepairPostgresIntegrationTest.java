package com.agentflow.agent.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.agentflow.agent.task.execution.TaskRunner;
import com.agentflow.agent.task.model.AgentTask;
import com.agentflow.agent.task.service.AgentTaskApplicationService;
import com.agentflow.agent.task.service.CreateAgentTaskCommand;
import com.agentflow.agent.trace.TaskEpisodeQueryService;
import com.agentflow.agent.trace.TaskTraceQueryService;
import com.agentflow.agent.trace.dto.PublicTaskTraceResponse;
import com.agentflow.agent.trace.dto.TaskEpisodeResponse;
import com.agentflow.infra.llm.LlmChatRequest;
import com.agentflow.infra.llm.LlmChatResult;
import com.agentflow.infra.llm.LlmGateway;
import com.agentflow.infra.llm.LlmTokenUsage;
import com.agentflow.knowledge.model.KnowledgeChunk;
import com.agentflow.knowledge.vector.ChunkVectorIdentityFactory;
import com.agentflow.knowledge.vector.EmbeddingGateway;
import com.agentflow.knowledge.vector.EmbeddingVector;
import com.agentflow.knowledge.vector.VectorSearchHit;
import com.agentflow.knowledge.vector.VectorStoreGateway;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Real PostgreSQL 18 acceptance for V1.3-C:
 * - V31 migration, expected_step_type generated column, and composite FK fk_llm_call_log_step_task_type enforcement;
 * - Single-attempt repair of Markdown-fenced dirty JSON -> tool execution -> COMPLETED + exact tokens + COMPLETE Episode;
 * - Second invalid output after repair terminates with AGENT_INVALID_DECISION (never 2nd repair);
 * - Insufficient remaining token budget skips repair (0 LLM_DECISION_REPAIR steps);
 * - Default decisionRepairEnabled=false preserves strict immediate failure without repair.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@EnabledIfSystemProperty(named = "agentflow.postgres.integration", matches = "true")
class V13CDecisionRepairPostgresIntegrationTest {
    private static final long USER_ID = 93301L;
    private static final long KB_ID = 93310L;
    private static final long DOC_ID = 93320L;
    private static final long CHUNK_ID = 93321L;
    private static final long AGENT_REPAIR_ON = 93330L;
    private static final long AGENT_REPAIR_DEFAULT_OFF = 93331L;
    private static final long AGENT_TIGHT_BUDGET = 93332L;

    @Autowired private JdbcTemplate jdbc;
    @Autowired private AgentTaskApplicationService taskApplication;
    @Autowired private TaskRunner taskRunner;
    @Autowired private TaskTraceQueryService traceQueryService;
    @Autowired private TaskEpisodeQueryService episodeQueryService;

    @MockBean private LlmGateway llmGateway;
    @MockBean private EmbeddingGateway embeddingGateway;
    @MockBean private VectorStoreGateway vectorStoreGateway;
    @MockBean private com.agentflow.agent.task.dispatch.TaskDispatcher taskDispatcher;

    private KnowledgeChunk readyChunk;
    private Long orderQueryToolId;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", () -> System.getProperty("agentflow.postgres.url"));
        r.add("spring.datasource.username", () -> System.getProperty("agentflow.postgres.user"));
        r.add("spring.datasource.password", () -> System.getProperty("agentflow.postgres.password", ""));
        r.add("spring.datasource.hikari.maximum-pool-size", () -> "8");
        r.add("mybatis-plus.configuration.log-impl", () -> "org.apache.ibatis.logging.nologging.NoLoggingImpl");
        r.add("logging.level.com.agentflow", () -> "WARN");
        r.add("agentflow.security.jwt.secret-base64", () -> "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=");
    }

    @BeforeEach
    void setUp() {
        reset(llmGateway, embeddingGateway, vectorStoreGateway, taskDispatcher);
        jdbc.execute("""
                TRUNCATE TABLE approval_request, demo_support_ticket, policy_check_log, tool_call_log,
                rag_retrieval_hit, rag_retrieval_log, llm_call_log, agent_step, agent_task_event,
                agent_task, agent_conversation, agent_config_version, agent_tool_binding,
                agent_knowledge_binding, knowledge_document_reprocess_task,
                knowledge_document_deletion_task, knowledge_chunk, knowledge_document,
                knowledge_base, agent_app CASCADE
                """);
        jdbc.update("DELETE FROM app_user WHERE id = ?", USER_ID);
        jdbc.update("""
                INSERT INTO app_user (id, username, email, password_hash, display_name, role, status)
                VALUES (?, 'v13c_user', 'v13c@example.test', 'hash', 'V13C User', 'USER', 'ACTIVE')
                """, USER_ID);
        jdbc.update("""
                INSERT INTO knowledge_base (id, user_id, name, description, embedding_provider, embedding_model,
                    chunk_size, chunk_overlap, status)
                VALUES (?, ?, 'V13C KB', 'kb', 'dashscope', 'text-embedding-v4', 800, 120, 'ACTIVE')
                """, KB_ID, USER_ID);
        jdbc.update("""
                INSERT INTO knowledge_document (id, knowledge_base_id, user_id, file_name, file_type,
                    mime_type, file_size, storage_bucket, storage_object_key, parse_status, vector_generation)
                VALUES (?, ?, ?, 'repair.md', 'MD', 'text/markdown', 128, 'local-fs', 'v13c/r.md', 'COMPLETED', 0)
                """, DOC_ID, KB_ID, USER_ID);

        readyChunk = new KnowledgeChunk();
        readyChunk.setId(CHUNK_ID);
        readyChunk.setDocumentId(DOC_ID);
        readyChunk.setKnowledgeBaseId(KB_ID);
        readyChunk.setUserId(USER_ID);
        readyChunk.setChunkIndex(0);
        readyChunk.setVectorGeneration(0L);
        readyChunk.setChunkStrategyVersion("structured-token-v1");
        readyChunk.setVectorizationStatus("COMPLETED");
        readyChunk.setContent("E_PAY_TIMEOUT 支付超时请先通过 order_query 核验订单状态。");
        var identity = ChunkVectorIdentityFactory.create(readyChunk);
        readyChunk.setContentHash(identity.contentHash());
        readyChunk.setVectorId(identity.vectorId());
        jdbc.update("""
                INSERT INTO knowledge_chunk (id, document_id, knowledge_base_id, user_id, chunk_index,
                    content, token_count, char_count, content_hash, vector_id, vector_generation,
                    vectorization_status, chunk_strategy_version)
                VALUES (?, ?, ?, ?, 0, ?, 24, ?, ?, ?, 0, 'COMPLETED', 'structured-token-v1')
                """, CHUNK_ID, DOC_ID, KB_ID, USER_ID, readyChunk.getContent(), readyChunk.getContent().length(),
                readyChunk.getContentHash(), readyChunk.getVectorId());

        orderQueryToolId = jdbc.queryForObject(
                "SELECT id FROM tool_definition WHERE tool_code = 'order_query'", Long.class);

        insertAgent(AGENT_REPAIR_ON, "V13C Repair Enabled", 16000, Boolean.TRUE);
        insertAgent(AGENT_REPAIR_DEFAULT_OFF, "V13C Default Off", 16000, null);
        insertAgent(AGENT_TIGHT_BUDGET, "V13C Tight Budget", 8000, Boolean.TRUE);

        when(embeddingGateway.embed(any())).thenReturn(new EmbeddingVector(Collections.nCopies(1024, 0.25f)));
        when(vectorStoreGateway.search(any())).thenReturn(List.of(
                new VectorSearchHit(readyChunk.getVectorId(), readyChunk.getId(), 0.92, readyChunk.getContentHash())
        ));
    }

    private void insertAgent(long id, String name, int maxTokens, Boolean repairEnabled) {
        jdbc.update("""
                INSERT INTO agent_app (id, user_id, name, description, system_prompt, model_provider,
                    model_name, temperature, top_p, max_steps, max_tool_calls, max_tokens,
                    timeout_seconds, decision_repair_enabled, status)
                VALUES (?, ?, ?, 'desc', '你是支付诊断助手。', 'openai-compatible',
                    'repair-model', 0.2, 0.8, 5, 2, ?, 120, ?, 'ACTIVE')
                """, id, USER_ID, name, maxTokens, repairEnabled);
        jdbc.update("""
                INSERT INTO agent_knowledge_binding (id, user_id, agent_id, knowledge_base_id, priority)
                VALUES (?, ?, ?, ?, 0)
                """, id + 1000, USER_ID, id, KB_ID);
        jdbc.update("""
                INSERT INTO agent_tool_binding (id, user_id, agent_id, tool_id, enabled, priority)
                VALUES (?, ?, ?, ?, TRUE, 0)
                """, id + 2000, USER_ID, id, orderQueryToolId);
    }

    @Test
    void repairsMarkdownFencedDirtyJsonOnceExecutesToolAccountsExactTokensAndProducesCompleteEpisode() {
        List<LlmChatRequest> observedRequests = new ArrayList<>();
        AtomicInteger callNo = new AtomicInteger();
        when(llmGateway.chat(any(LlmChatRequest.class))).thenAnswer(inv -> {
            LlmChatRequest req = inv.getArgument(0);
            observedRequests.add(req);
            int idx = callNo.incrementAndGet();
            return switch (idx) {
                case 1 -> new LlmChatResult(
                        "```json\n{\"type\":\"CALL_TOOL\",\"toolCode\":\"order_query\",\"arguments\":{\"orderNo\":\"order_1024\"},\"reason\":\"查询订单状态\"}\n```",
                        "repair-model", "stop", LlmTokenUsage.known(120, 30, 150), "req-dec-1", 15L);
                case 2 -> new LlmChatResult(
                        "{\"type\":\"CALL_TOOL\",\"toolCode\":\"order_query\",\"arguments\":{\"orderNo\":\"order_1024\"},\"reason\":\"查询订单状态\"}",
                        "repair-model", "stop", LlmTokenUsage.known(100, 25, 125), "req-repair-1", 12L);
                case 3 -> new LlmChatResult(
                        "{\"type\":\"FINISH\",\"answerPlan\":\"结合订单状态与 [S1] 输出诊断结论\"}",
                        "repair-model", "stop", LlmTokenUsage.known(140, 20, 160), "req-dec-2", 14L);
                case 4 -> new LlmChatResult(
                        "已核验 order_1024 订单记录并依据 [S1] 完成超时排查。",
                        "repair-model", "stop", LlmTokenUsage.known(150, 35, 185), "req-final", 20L);
                default -> throw new AssertionError("Unexpected LLM call #" + idx);
            };
        });

        AgentTask task = taskApplication.createTask(new CreateAgentTaskCommand(
                USER_ID, AGENT_REPAIR_ON, "v13c-repair-success", "排查 order_1024 超时原因"));
        taskRunner.run(task.getId());

        PublicTaskTraceResponse trace = traceQueryService.findOwnedPublicTrace(USER_ID, task.getId());
        assertThat(trace.task().status()).isEqualTo("COMPLETED");
        assertThat(trace.task().finalAnswer()).contains("order_1024", "[S1]");
        assertThat(trace.task().decisionTurnsUsed()).isEqualTo(2);
        assertThat(trace.task().toolCallsUsed()).isEqualTo(1);
        // Exact sum across primary failed DECISION (150) + DECISION_REPAIR (125) + turn2 DECISION (160) + FINAL (185) = 620
        assertThat(trace.task().inputTokens()).isEqualTo(120 + 100 + 140 + 150);
        assertThat(trace.task().outputTokens()).isEqualTo(30 + 25 + 20 + 35);
        assertThat(trace.task().totalTokens()).isEqualTo(620);
        assertThat(trace.task().tokenUsageQuality()).isEqualTo("EXACT");

        // Verify repair prompt contained the untrusted malformed output and preserved availableTools whitelist.
        String repairUserPayload = observedRequests.get(1).messages().getLast().content();
        assertThat(repairUserPayload).contains("malformedDecisionOutput", "```json", "order_query");

        // Verify Trace step sequence & LLM call types (including expected_step_type generated column in PG!).
        assertThat(trace.steps().stream().map(PublicTaskTraceResponse.Step::stepType))
                .containsExactly("PRE_RETRIEVAL", "LLM_DECISION", "LLM_DECISION_REPAIR",
                        "TOOL_CALL", "LLM_DECISION", "LLM_FINAL_GENERATION");
        assertThat(trace.steps().get(1).status()).isEqualTo("FAILED");
        assertThat(trace.steps().get(1).errorCode()).isEqualTo("AGENT_INVALID_DECISION");
        assertThat(trace.steps().get(2).status()).isEqualTo("SUCCESS");
        assertThat(trace.steps().get(2).summary().path("repaired").asBoolean()).isTrue();
        assertThat(trace.steps().get(2).summary().path("repairAttempt").asInt()).isEqualTo(1);
        assertThat(trace.steps().get(2).llmCalls()).hasSize(1);
        assertThat(trace.steps().get(2).llmCalls().getFirst().callType()).isEqualTo("DECISION_REPAIR");
        assertThat(trace.steps().get(2).llmCalls().getFirst().status()).isEqualTo("SUCCESS");

        String generatedExpectedStep = jdbc.queryForObject(
                "SELECT expected_step_type FROM llm_call_log WHERE task_id = ? AND call_type = 'DECISION_REPAIR'",
                String.class, task.getId());
        assertThat(generatedExpectedStep).isEqualTo("LLM_DECISION_REPAIR");

        // Negative V31/V19 composite FK test: cross-wiring DECISION_REPAIR onto LLM_DECISION step MUST fail!
        Long decisionStepId = Long.parseLong(trace.steps().get(1).id());
        Long repairStepId = Long.parseLong(trace.steps().get(2).id());
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO llm_call_log (id, task_id, step_id, call_type, provider, requested_model,
                    request_snapshot, response_text, usage_quality, latency_ms, status, created_at)
                VALUES (999901, ?, ?, 'DECISION_REPAIR', 'openai-compatible', 'm', '{}'::jsonb,
                    NULL, 'UNKNOWN', 1, 'FAILED', now())
                """, task.getId(), decisionStepId))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO llm_call_log (id, task_id, step_id, call_type, provider, requested_model,
                    request_snapshot, response_text, usage_quality, latency_ms, status, created_at)
                VALUES (999902, ?, ?, 'DECISION', 'openai-compatible', 'm', '{}'::jsonb,
                    NULL, 'UNKNOWN', 1, 'FAILED', now())
                """, task.getId(), repairStepId))
                .isInstanceOf(DataIntegrityViolationException.class);

        TaskEpisodeResponse episode = episodeQueryService.findOwnedEpisode(USER_ID, task.getId());
        assertThat(episode.completeness().path("status").asText()).isEqualTo("COMPLETE");
        assertThat(episode.completeness().path("missingSources").isEmpty()).isTrue();
    }

    @Test
    void secondMalformedOutputFailsAfterSingleRepairAttemptWithoutLooping() {
        when(llmGateway.chat(any(LlmChatRequest.class))).thenReturn(
                new LlmChatResult("```json\n{\"type\":\"FINISH\"}\n```",
                        "repair-model", "stop", LlmTokenUsage.known(100, 15, 115), "bad-1", 10L),
                new LlmChatResult("still not valid json at all",
                        "repair-model", "stop", LlmTokenUsage.known(90, 12, 102), "bad-2", 9L)
        );

        AgentTask task = taskApplication.createTask(new CreateAgentTaskCommand(
                USER_ID, AGENT_REPAIR_ON, "v13c-double-bad", "双次非法输出测试"));
        taskRunner.run(task.getId());

        verify(llmGateway, times(2)).chat(any(LlmChatRequest.class));
        PublicTaskTraceResponse trace = traceQueryService.findOwnedPublicTrace(USER_ID, task.getId());
        assertThat(trace.task().status()).isEqualTo("FAILED");
        assertThat(trace.task().errorCode()).isEqualTo("AGENT_INVALID_DECISION");
        assertThat(trace.task().finalAnswer()).isNull();
        assertThat(trace.task().totalTokens()).isEqualTo(217);
        assertThat(trace.steps().stream().map(PublicTaskTraceResponse.Step::stepType))
                .containsExactly("PRE_RETRIEVAL", "LLM_DECISION", "LLM_DECISION_REPAIR");
        assertThat(trace.steps().get(2).status()).isEqualTo("FAILED");
        assertThat(trace.steps().get(2).llmCalls().getFirst().callType()).isEqualTo("DECISION_REPAIR");
        assertThat(trace.steps().get(2).llmCalls().getFirst().status()).isEqualTo("FAILED");
        assertThat(episodeQueryService.findOwnedEpisode(USER_ID, task.getId())
                .completeness().path("status").asText()).isEqualTo("COMPLETE");
    }

    @Test
    void insufficientRemainingBudgetSkipsRepairAndDefaultDisabledPreservesStrictFailure() {
        // 1) Tight budget (maxTokens=8000, finalReserve=2000): primary runs and consumes 4500 tokens ->
        // remaining budget after reserving finalInput + finalReserve(2000) is insufficient for repair -> skips repair!
        when(llmGateway.chat(any(LlmChatRequest.class))).thenReturn(
                new LlmChatResult("```json\n{\"type\":\"FINISH\",\"answerPlan\":\"ok\"}\n```",
                        "repair-model", "stop", LlmTokenUsage.known(4200, 300, 4500), "tight-1", 10L)
        );
        AgentTask tightTask = taskApplication.createTask(new CreateAgentTaskCommand(
                USER_ID, AGENT_TIGHT_BUDGET, "v13c-tight-budget", "预算不足跳过修复测试"));
        taskRunner.run(tightTask.getId());

        verify(llmGateway, times(1)).chat(any(LlmChatRequest.class));
        PublicTaskTraceResponse tightTrace = traceQueryService.findOwnedPublicTrace(USER_ID, tightTask.getId());
        assertThat(tightTrace.task().status()).isEqualTo("FAILED");
        assertThat(tightTrace.task().errorCode()).isEqualTo("AGENT_INVALID_DECISION");
        assertThat(tightTrace.steps().stream().map(PublicTaskTraceResponse.Step::stepType))
                .containsExactly("PRE_RETRIEVAL", "LLM_DECISION");
        assertThat(episodeQueryService.findOwnedEpisode(USER_ID, tightTask.getId())
                .completeness().path("status").asText()).isEqualTo("COMPLETE");

        // 2) Default decisionRepairEnabled = false: fails immediately with 0 repair steps even with ample budget.
        reset(llmGateway);
        when(llmGateway.chat(any(LlmChatRequest.class))).thenReturn(
                new LlmChatResult("```json\n{\"type\":\"FINISH\",\"answerPlan\":\"ok\"}\n```",
                        "repair-model", "stop", LlmTokenUsage.known(100, 20, 120), "default-off-1", 10L)
        );
        AgentTask defaultOffTask = taskApplication.createTask(new CreateAgentTaskCommand(
                USER_ID, AGENT_REPAIR_DEFAULT_OFF, "v13c-default-off", "默认关闭修复测试"));
        taskRunner.run(defaultOffTask.getId());

        verify(llmGateway, times(1)).chat(any(LlmChatRequest.class));
        PublicTaskTraceResponse offTrace = traceQueryService.findOwnedPublicTrace(USER_ID, defaultOffTask.getId());
        assertThat(offTrace.task().status()).isEqualTo("FAILED");
        assertThat(offTrace.task().errorCode()).isEqualTo("AGENT_INVALID_DECISION");
        assertThat(offTrace.steps().stream().map(PublicTaskTraceResponse.Step::stepType))
                .containsExactly("PRE_RETRIEVAL", "LLM_DECISION");
        assertThat(episodeQueryService.findOwnedEpisode(USER_ID, defaultOffTask.getId())
                .completeness().path("status").asText()).isEqualTo("COMPLETE");
    }
}
