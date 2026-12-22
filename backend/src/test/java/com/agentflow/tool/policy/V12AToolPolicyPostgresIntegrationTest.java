package com.agentflow.tool.policy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

import com.agentflow.agent.configversion.ConfigCanonicalJson;
import com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot;
import com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot.ToolSnapshot;
import com.agentflow.agent.task.execution.TaskRunner;
import com.agentflow.agent.task.model.AgentTask;
import com.agentflow.agent.task.service.AgentTaskApplicationService;
import com.agentflow.agent.task.service.CreateAgentTaskCommand;
import com.agentflow.agent.trace.ExecutionRecorder;
import com.agentflow.agent.trace.ExecutionRecorderFactory;
import com.agentflow.agent.trace.StepHandle;
import com.agentflow.agent.trace.StepType;
import com.agentflow.agent.trace.TaskEpisodeQueryService;
import com.agentflow.agent.trace.TaskTraceQueryService;
import com.agentflow.agent.trace.dto.PublicTaskTraceResponse;
import com.agentflow.agent.trace.dto.TaskEpisodeResponse;
import com.agentflow.common.error.BusinessException;
import com.agentflow.common.error.ErrorCode;
import com.agentflow.infra.llm.LlmChatResult;
import com.agentflow.infra.llm.LlmGateway;
import com.agentflow.infra.llm.LlmTokenUsage;
import com.agentflow.knowledge.vector.ChunkVectorIdentityFactory;
import com.agentflow.knowledge.vector.EmbeddingGateway;
import com.agentflow.knowledge.vector.EmbeddingVector;
import com.agentflow.knowledge.vector.VectorSearchHit;
import com.agentflow.knowledge.vector.VectorStoreGateway;
import com.agentflow.tool.DefaultToolRuntime;
import com.agentflow.tool.ToolExecutionCommand;
import com.agentflow.tool.ToolSchemaFingerprint;
import com.agentflow.tool.ToolSideEffectClass;
import com.agentflow.tool.ToolTaskExecutionException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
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

/** Real PostgreSQL 18 acceptance for V1.2-A: V27 schema, hard-check ordering, ToolPolicy audit & Trace/Episode. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@EnabledIfSystemProperty(named = "agentflow.postgres.integration", matches = "true")
class V12AToolPolicyPostgresIntegrationTest {
    private static final long USER_ID = 92101L;
    private static final long KB_ID = 92102L;
    private static final long DOC_ID = 92103L;
    private static final long CHUNK_ID = 92104L;
    private static final long AGENT_ID = 92105L;
    private static final long ORDER_TOOL_ID = 270000000000000001L;
    private static final String CHUNK_CONTENT = "Order order_1024 failed due to E_PAY_TIMEOUT.";
    private static final String CHUNK_VECTOR_ID = "12121212-1212-4121-8121-121212121212";

    @Autowired private JdbcTemplate jdbc;
    @Autowired private AgentTaskApplicationService taskApplication;
    @Autowired private TaskRunner taskRunner;
    @Autowired private TaskTraceQueryService traceQueryService;
    @Autowired private TaskEpisodeQueryService episodeQueryService;
    @Autowired private DefaultToolRuntime toolRuntime;
    @Autowired private ExecutionRecorderFactory recorderFactory;
    @Autowired private ObjectMapper objectMapper;

    @MockBean private LlmGateway llmGateway;
    @MockBean private EmbeddingGateway embeddingGateway;
    @MockBean private VectorStoreGateway vectorStoreGateway;
    @MockBean private com.agentflow.agent.task.dispatch.TaskDispatcher taskDispatcher;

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
                TRUNCATE TABLE policy_check_log, tool_call_log, rag_retrieval_hit, rag_retrieval_log,
                llm_call_log, agent_step, agent_task_event, agent_task, agent_conversation,
                agent_config_version, agent_tool_binding, agent_knowledge_binding,
                knowledge_document_reprocess_task, knowledge_document_deletion_task,
                knowledge_chunk, knowledge_document, knowledge_base, agent_app CASCADE
                """);
        jdbc.update("DELETE FROM app_user WHERE id = ?", USER_ID);
        jdbc.update("""
                INSERT INTO app_user (id, username, email, password_hash, display_name, role, status)
                VALUES (?, 'v12a_user', 'v12a_user@example.test', 'hash', 'V12A User', 'USER', 'ACTIVE')
                """, USER_ID);
        jdbc.update("""
                INSERT INTO knowledge_base (id, user_id, name, description, embedding_provider, embedding_model,
                    chunk_size, chunk_overlap, status)
                VALUES (?, ?, 'V12A KB', 'kb', 'dashscope', 'text-embedding-v4', 800, 120, 'ACTIVE')
                """, KB_ID, USER_ID);
        jdbc.update("""
                INSERT INTO knowledge_document (id, knowledge_base_id, user_id, file_name, file_type,
                    mime_type, file_size, storage_bucket, storage_object_key, parse_status, vector_generation)
                VALUES (?, ?, ?, 'pay.md', 'MD', 'text/markdown', 64, 'local-fs', 'v12a/pay.md', 'COMPLETED', 0)
                """, DOC_ID, KB_ID, USER_ID);
        jdbc.update("""
                INSERT INTO knowledge_chunk (id, document_id, knowledge_base_id, user_id, chunk_index,
                    content, token_count, char_count, content_hash, vector_id, vector_generation,
                    vectorization_status, chunk_strategy_version)
                VALUES (?, ?, ?, ?, 0, ?, 12, ?, ?, ?, 0, 'COMPLETED', 'structured-token-v1')
                """, CHUNK_ID, DOC_ID, KB_ID, USER_ID, CHUNK_CONTENT, CHUNK_CONTENT.length(),
                ChunkVectorIdentityFactory.contentHash(CHUNK_CONTENT), CHUNK_VECTOR_ID);
        jdbc.update("""
                INSERT INTO agent_app (id, user_id, name, system_prompt, model_provider, model_name,
                    temperature, top_p, max_steps, max_tool_calls, max_tokens, timeout_seconds, status)
                VALUES (?, ?, 'V12A Agent', 'Diagnose order issues safely.', 'openai-compatible', 'test-model',
                    0.2, 0.8, 6, 4, 8000, 120, 'ACTIVE')
                """, AGENT_ID, USER_ID);
        jdbc.update("""
                INSERT INTO agent_knowledge_binding (id, user_id, agent_id, knowledge_base_id, priority, created_at, updated_at)
                VALUES (92106, ?, ?, ?, 0, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """, USER_ID, AGENT_ID, KB_ID);
        jdbc.update("""
                INSERT INTO agent_tool_binding (id, user_id, agent_id, tool_id, enabled, priority, created_at, updated_at)
                VALUES (92107, ?, ?, ?, TRUE, 0, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                """, USER_ID, AGENT_ID, ORDER_TOOL_ID);

        List<Float> values = new java.util.ArrayList<>(1024);
        values.add(1.0f);
        for (int i = 1; i < 1024; i++) {
            values.add(0.0f);
        }
        when(embeddingGateway.embed(any())).thenReturn(new EmbeddingVector(values));
        when(vectorStoreGateway.search(any())).thenReturn(List.of(new VectorSearchHit(
                CHUNK_VECTOR_ID, CHUNK_ID, 0.92d, ChunkVectorIdentityFactory.contentHash(CHUNK_CONTENT)
        )));
    }

    @Test
    void shouldVerifyV27MigrationConstraintsAndAllowPolicyProjectionIntoTraceAndEpisode() throws Exception {
        assertThat(jdbc.queryForObject(
                "SELECT side_effect_class FROM tool_definition WHERE id = ?", String.class, ORDER_TOOL_ID
        )).isEqualTo("READ_ONLY");
        assertThatThrownBy(() -> jdbc.update(
                "UPDATE tool_definition SET side_effect_class = 'INVALID_CLASS' WHERE id = ?", ORDER_TOOL_ID
        )).isInstanceOf(DataIntegrityViolationException.class);

        AtomicInteger calls = new AtomicInteger();
        when(llmGateway.chat(any())).thenAnswer(inv -> switch (calls.incrementAndGet()) {
            case 1 -> new LlmChatResult(
                    "{\"type\":\"CALL_TOOL\",\"toolCode\":\"order_query\",\"arguments\":{\"orderNo\":\"order_1024\"},\"reason\":\"check order\"}",
                    "test-model", "stop", new LlmTokenUsage(50, 20, 70), "req-1", 12L);
            case 2 -> new LlmChatResult(
                    "{\"type\":\"FINISH\",\"answerPlan\":\"summarize order\"}",
                    "test-model", "stop", new LlmTokenUsage(60, 15, 75), "req-2", 10L);
            default -> new LlmChatResult(
                    "Order order_1024 failed with E_PAY_TIMEOUT [S1].",
                    "test-model", "stop", new LlmTokenUsage(70, 25, 95), "req-3", 15L);
        });

        AgentTask created = taskApplication.createTask(new CreateAgentTaskCommand(
                USER_ID, AGENT_ID, "v12a-allow-1", "Check order_1024"
        ));
        taskRunner.run(created.getId());

        PublicTaskTraceResponse trace = traceQueryService.findOwnedPublicTrace(USER_ID, created.getId());
        assertThat(trace.task().status()).isEqualTo("COMPLETED");
        assertThat(trace.executionSnapshot().path("tools").get(0).path("sideEffectClass").asText())
                .isEqualTo("READ_ONLY");
        assertThat(trace.policyChecks()).hasSize(1);
        var check = trace.policyChecks().getFirst();
        assertThat(check.toolCode()).isEqualTo("order_query");
        assertThat(check.policyVersion()).isEqualTo(ToolPolicyEvaluator.POLICY_VERSION);
        assertThat(check.decision()).isEqualTo("ALLOW");
        assertThat(check.policyCodes()).containsExactly(ToolPolicyEvaluator.RULE_READ_ONLY_ALLOW);
        assertThat(check.inputFingerprint()).isEqualTo(
                ConfigCanonicalJson.sha256(objectMapper.readTree("{\"orderNo\":\"order_1024\"}"))
        );

        TaskEpisodeResponse episode = episodeQueryService.findOwnedEpisode(USER_ID, created.getId());
        assertThat(episode.completeness().path("status").asText()).isEqualTo("COMPLETE");
        assertThat(episode.completeness().path("counts").path("policyChecks").asLong()).isEqualTo(1L);
        assertThat(episode.source().path("policyChecks")).hasSize(1);
    }

    @Test
    void shouldBlockSensitiveArgumentsViaPolicyAfterHardValidationPasses() {
        String leakedSecret = "sk-v12a9876543210secret";
        when(llmGateway.chat(any())).thenReturn(new LlmChatResult(
                "{\"type\":\"CALL_TOOL\",\"toolCode\":\"order_query\",\"arguments\":{\"orderNo\":\""
                        + leakedSecret + "\"},\"reason\":\"inject secret\"}",
                "test-model", "stop", new LlmTokenUsage(40, 20, 60), "req-block", 10L
        ));

        AgentTask created = taskApplication.createTask(new CreateAgentTaskCommand(
                USER_ID, AGENT_ID, "v12a-block-1", "Check secret order"
        ));
        taskRunner.run(created.getId());

        PublicTaskTraceResponse trace = traceQueryService.findOwnedPublicTrace(USER_ID, created.getId());
        assertThat(trace.task().status()).isEqualTo("FAILED");
        assertThat(trace.task().errorCode()).isEqualTo("TOOL_POLICY_BLOCKED");
        assertThat(trace.policyChecks()).hasSize(1);
        var check = trace.policyChecks().getFirst();
        assertThat(check.decision()).isEqualTo("BLOCK");
        assertThat(check.policyCodes()).containsExactly(ToolPolicyEvaluator.RULE_SENSITIVE_ARG_CHECK);
        assertThat(check.safeReason()).doesNotContain(leakedSecret);

        assertThat(jdbc.queryForObject(
                "SELECT status || ':' || error_code FROM tool_call_log WHERE task_id = ?",
                String.class, created.getId()
        )).isEqualTo("REJECTED:TOOL_POLICY_BLOCKED");

        TaskEpisodeResponse episode = episodeQueryService.findOwnedEpisode(USER_ID, created.getId());
        assertThat(episode.completeness().path("status").asText()).isEqualTo("COMPLETE");
    }

    @Test
    void shouldRejectHardValidationFailureBeforePolicyEvaluationLeavesZeroPolicyCheckRows() throws Exception {
        AgentTask created = taskApplication.createTask(new CreateAgentTaskCommand(
                USER_ID, AGENT_ID, "v12a-hard-first-1", "Hard validation order"
        ));
        jdbc.update("UPDATE agent_task SET status='RUNNING', phase='EXECUTING_TOOL', started_at=CURRENT_TIMESTAMP WHERE id=?",
                created.getId());
        ExecutionRecorder recorder = recorderFactory.open(created.getId());
        StepHandle step = recorder.startStep(StepType.TOOL_CALL, "Hard check before policy");

        AgentTaskExecutionSnapshot snapshot = objectMapper.readValue(
                jdbc.queryForObject("SELECT execution_snapshot::text FROM agent_task WHERE id = ?",
                        String.class, created.getId()),
                AgentTaskExecutionSnapshot.class
        );

        // 1. Missing required argument -> fails hard validation, zero policy_check_log rows
        assertThatThrownBy(() -> toolRuntime.execute(ToolExecutionCommand.taskScoped(
                ORDER_TOOL_ID, created.getId(), step.stepId(), USER_ID, AGENT_ID,
                snapshot, objectMapper.createObjectNode(), Instant.now().plusSeconds(30), () -> { }
        ))).isInstanceOf(BusinessException.class)
                .extracting(ex -> ((BusinessException) ex).getErrorCode())
                .isEqualTo(ErrorCode.TOOL_ARGUMENT_INVALID);

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM policy_check_log WHERE task_id = ?", Integer.class, created.getId()
        )).isZero();

        // 2. Tampered inputSchemaHash -> fails hard validation, zero policy_check_log rows
        ToolSnapshot orig = snapshot.tools().getFirst();
        ToolSnapshot tampered = new ToolSnapshot(
                orig.toolId(), orig.toolCode(), orig.name(), orig.description(),
                orig.inputSchema(), "0".repeat(64), orig.implementationVersion(), orig.timeoutMs(),
                orig.toolType(), orig.mcpServerId(), orig.mcpServerCode(),
                orig.effectiveSideEffectClass(), orig.effectiveRequiresConfirmation(), orig.effectivePermissionLevel()
        );
        AgentTaskExecutionSnapshot tamperedSnapshot = new AgentTaskExecutionSnapshot(
                snapshot.snapshotVersion(), snapshot.agent(), snapshot.runtime(), snapshot.chatModel(),
                snapshot.retrieval(), List.of(tampered), snapshot.executionSettings()
        );
        assertThatThrownBy(() -> toolRuntime.execute(ToolExecutionCommand.taskScoped(
                ORDER_TOOL_ID, created.getId(), step.stepId(), USER_ID, AGENT_ID,
                tamperedSnapshot, objectMapper.readTree("{\"orderNo\":\"order_1024\"}"),
                Instant.now().plusSeconds(30), () -> { }
        ))).isInstanceOf(ToolTaskExecutionException.class)
                .extracting(ex -> ((ToolTaskExecutionException) ex).errorCode())
                .isEqualTo("TOOL_SNAPSHOT_MISMATCH");

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM policy_check_log WHERE task_id = ?", Integer.class, created.getId()
        )).isZero();

        // 3. NON_IDEMPOTENT_WRITE tool blocked by ToolPolicy after hard check
        String origSideEffect = jdbc.queryForObject(
                "SELECT side_effect_class FROM tool_definition WHERE id = ?", String.class, ORDER_TOOL_ID);
        String origConfig = jdbc.queryForObject(
                "SELECT config::text FROM tool_definition WHERE id = ?", String.class, ORDER_TOOL_ID);
        try {
            jdbc.update("""
                    UPDATE tool_definition
                    SET side_effect_class = ?, config = '{"handler":"orderQueryTool","readonly":false}'::jsonb
                    WHERE id = ?
                    """, ToolSideEffectClass.NON_IDEMPOTENT_WRITE.name(), ORDER_TOOL_ID);
            ToolSnapshot nonIdempotent = new ToolSnapshot(
                    orig.toolId(), orig.toolCode(), orig.name(), orig.description(),
                    orig.inputSchema(), ToolSchemaFingerprint.sha256(orig.inputSchema()),
                    orig.implementationVersion(), orig.timeoutMs(),
                    orig.toolType(), orig.mcpServerId(), orig.mcpServerCode(),
                    ToolSideEffectClass.NON_IDEMPOTENT_WRITE.name(), false, "MEDIUM"
            );
            AgentTaskExecutionSnapshot nonIdempSnapshot = new AgentTaskExecutionSnapshot(
                    snapshot.snapshotVersion(), snapshot.agent(), snapshot.runtime(), snapshot.chatModel(),
                    snapshot.retrieval(), List.of(nonIdempotent), snapshot.executionSettings()
            );
            assertThatThrownBy(() -> toolRuntime.execute(ToolExecutionCommand.taskScoped(
                    ORDER_TOOL_ID, created.getId(), step.stepId(), USER_ID, AGENT_ID,
                    nonIdempSnapshot, objectMapper.readTree("{\"orderNo\":\"order_1024\"}"),
                    Instant.now().plusSeconds(30), () -> { }
            ))).isInstanceOf(ToolPolicyBlockedException.class);

            assertThat(jdbc.queryForObject(
                    "SELECT decision || ':' || (policy_codes ->> 0) FROM policy_check_log WHERE task_id = ?",
                    String.class, created.getId()
            )).isEqualTo("BLOCK:RULE_NON_IDEMPOTENT_BLOCK");
        } finally {
            jdbc.update("UPDATE tool_definition SET side_effect_class = ?, config = CAST(? AS JSONB) WHERE id = ?",
                    origSideEffect, origConfig, ORDER_TOOL_ID);
        }
    }
}
