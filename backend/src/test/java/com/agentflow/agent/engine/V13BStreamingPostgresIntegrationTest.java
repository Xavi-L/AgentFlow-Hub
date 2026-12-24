package com.agentflow.agent.engine;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

import com.agentflow.agent.task.execution.TaskRunner;
import com.agentflow.agent.task.model.AgentTask;
import com.agentflow.agent.task.service.AgentTaskApplicationService;
import com.agentflow.agent.task.service.AgentTaskLifecycleTransactionService;
import com.agentflow.agent.task.service.CreateAgentTaskCommand;
import com.agentflow.agent.trace.TaskEpisodeQueryService;
import com.agentflow.agent.trace.TaskTraceQueryService;
import com.agentflow.agent.trace.dto.PublicTaskTraceResponse;
import com.agentflow.agent.trace.dto.TaskEpisodeResponse;
import com.agentflow.infra.llm.LlmChatRequest;
import com.agentflow.infra.llm.LlmChatResult;
import com.agentflow.infra.llm.LlmFailureMetadata;
import com.agentflow.infra.llm.LlmFailureType;
import com.agentflow.infra.llm.LlmGateway;
import com.agentflow.infra.llm.LlmGatewayException;
import com.agentflow.infra.llm.LlmTokenUsage;
import com.agentflow.knowledge.model.KnowledgeChunk;
import com.agentflow.knowledge.vector.ChunkVectorIdentityFactory;
import com.agentflow.knowledge.vector.EmbeddingGateway;
import com.agentflow.knowledge.vector.EmbeddingVector;
import com.agentflow.knowledge.vector.VectorSearchHit;
import com.agentflow.knowledge.vector.VectorStoreGateway;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Real PostgreSQL 18 acceptance for V1.3-B: V30 schema, incremental streaming ANSWER_CHUNK, TTFT, failure/cancel draft isolation. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@EnabledIfSystemProperty(named = "agentflow.postgres.integration", matches = "true")
class V13BStreamingPostgresIntegrationTest {
    private static final long USER_ID = 93201L;
    private static final long KB_ID = 93210L;
    private static final long DOC_ID = 93220L;
    private static final long CHUNK_ID = 93221L;
    private static final long AGENT_ID = 93230L;

    @Autowired private JdbcTemplate jdbc;
    @Autowired private AgentTaskApplicationService taskApplication;
    @Autowired private AgentTaskLifecycleTransactionService lifecycle;
    @Autowired private TaskRunner taskRunner;
    @Autowired private TaskTraceQueryService traceQueryService;
    @Autowired private TaskEpisodeQueryService episodeQueryService;
    @Autowired private ObjectMapper objectMapper;

    @MockBean private LlmGateway llmGateway;
    @MockBean private EmbeddingGateway embeddingGateway;
    @MockBean private VectorStoreGateway vectorStoreGateway;
    @MockBean private com.agentflow.agent.task.dispatch.TaskDispatcher taskDispatcher;

    private KnowledgeChunk readyChunk;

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
                VALUES (?, 'v13b_user', 'v13b@example.test', 'hash', 'V13B User', 'USER', 'ACTIVE')
                """, USER_ID);
        jdbc.update("""
                INSERT INTO knowledge_base (id, user_id, name, description, embedding_provider, embedding_model,
                    chunk_size, chunk_overlap, status)
                VALUES (?, ?, 'V13B KB', 'kb', 'dashscope', 'text-embedding-v4', 800, 120, 'ACTIVE')
                """, KB_ID, USER_ID);
        jdbc.update("""
                INSERT INTO knowledge_document (id, knowledge_base_id, user_id, file_name, file_type,
                    mime_type, file_size, storage_bucket, storage_object_key, parse_status, vector_generation)
                VALUES (?, ?, ?, 'streaming.md', 'MD', 'text/markdown', 128, 'local-fs', 'v13b/s.md', 'COMPLETED', 0)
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
        readyChunk.setContent("E_PAY_TIMEOUT 表示支付网关上游响应超时，请核对渠道对账单。");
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

        jdbc.update("""
                INSERT INTO agent_app (id, user_id, name, description, system_prompt, model_provider,
                    model_name, temperature, top_p, max_steps, max_tool_calls, max_tokens,
                    timeout_seconds, final_streaming_enabled, status)
                VALUES (?, ?, 'V13B Streaming Agent', 'desc', '你是支付诊断助手。', 'openai-compatible',
                    'stream-model', 0.2, 0.8, 5, 2, 16000, 120, TRUE, 'ACTIVE')
                """, AGENT_ID, USER_ID);
        jdbc.update("""
                INSERT INTO agent_knowledge_binding (id, user_id, agent_id, knowledge_base_id, priority)
                VALUES (93240, ?, ?, ?, 0)
                """, USER_ID, AGENT_ID, KB_ID);

        when(embeddingGateway.embed(any())).thenReturn(new EmbeddingVector(Collections.nCopies(1024, 0.25f)));
        when(vectorStoreGateway.search(any())).thenReturn(List.of(
                new VectorSearchHit(readyChunk.getVectorId(), readyChunk.getId(), 0.92, readyChunk.getContentHash())
        ));
    }

    @Test
    void streamsBatchedAnswerChunksWithoutDuplicationRecordsTtftAndEstimatesMissingUsage() throws Exception {
        String part1 = "第一阶段流式诊断分析：" + "支付网关响应超时排查要点。".repeat(12); // > 256 bytes
        String part2 = "第二阶段最终结论：依据 [S1]，请核对渠道对账单后再决定是否重试。";
        String expectedFull = part1 + part2;

        when(llmGateway.chat(any())).thenReturn(new LlmChatResult(
                "{\"type\":\"FINISH\",\"answerPlan\":\"Stream payment timeout explanation\"}",
                "stream-model", "stop", LlmTokenUsage.known(100, 20, 120), "dec-1", 10L));
        when(llmGateway.streamChat(any(LlmChatRequest.class), any())).thenAnswer(inv -> {
            Consumer<String> onDelta = inv.getArgument(1);
            onDelta.accept(part1);
            onDelta.accept(part2);
            // Omit provider usage intentionally to verify conservative ESTIMATED accounting (never 0).
            return new LlmChatResult(expectedFull, "stream-model", "stop",
                    LlmTokenUsage.unknown(), "stream-req-1", 120L, 18L);
        });

        AgentTask task = taskApplication.createTask(new CreateAgentTaskCommand(
                USER_ID, AGENT_ID, "v13b-stream-ok", "解释 E_PAY_TIMEOUT"));
        taskRunner.run(task.getId());

        PublicTaskTraceResponse trace = traceQueryService.findOwnedPublicTrace(USER_ID, task.getId());
        assertThat(trace.task().status()).isEqualTo("COMPLETED");
        assertThat(trace.task().finalAnswer()).isEqualTo(expectedFull);
        assertThat(trace.task().citations()).hasSize(1);
        assertThat(trace.task().tokenUsageQuality()).isEqualTo("MIXED"); // DECISION exact + FINAL estimated
        assertThat(trace.task().outputTokens()).isGreaterThan(20); // NEVER 0 for streamed final

        var answerChunks = trace.events().stream()
                .filter(e -> "ANSWER_CHUNK".equals(e.eventType()))
                .toList();
        assertThat(answerChunks).hasSize(2);
        String rebuilt = answerChunks.stream()
                .map(e -> e.payload().path("text").asText())
                .reduce("", String::concat);
        assertThat(rebuilt).isEqualTo(expectedFull);
        for (int i = 0; i < answerChunks.size(); i++) {
            assertThat(answerChunks.get(i).payload().path("chunkIndex").asInt()).isEqualTo(i);
            assertThat(objectMapper.writeValueAsBytes(answerChunks.get(i).payload()).length)
                    .isLessThanOrEqualTo(StreamChunkAggregator.MAX_EVENT_PAYLOAD_BYTES);
        }

        var finalCall = trace.steps().stream()
                .flatMap(s -> s.llmCalls().stream())
                .filter(c -> "FINAL_GENERATION".equals(c.callType()))
                .findFirst().orElseThrow();
        assertThat(finalCall.streamingApplied()).isTrue();
        assertThat(finalCall.firstTokenLatencyMs()).isEqualTo(18L);
        assertThat(finalCall.usageQuality()).isEqualTo("ESTIMATED");
        assertThat(finalCall.outputTokens()).isGreaterThan(0);

        TaskEpisodeResponse episode = episodeQueryService.findOwnedEpisode(USER_ID, task.getId());
        assertThat(episode.completeness().path("status").asText()).isEqualTo("COMPLETE");
    }

    @Test
    void citationFailureStreamInterruptionAndCancellationNeverPublishAuthoritativeAnswer() {
        // 1) Citation failure after streaming partial draft chunks
        when(llmGateway.chat(any())).thenReturn(new LlmChatResult(
                "{\"type\":\"FINISH\",\"answerPlan\":\"Answer\"}",
                "stream-model", "stop", LlmTokenUsage.known(80, 15, 95), "dec-cite", 8L));
        when(llmGateway.streamChat(any(LlmChatRequest.class), any())).thenAnswer(inv -> {
            Consumer<String> onDelta = inv.getArgument(1);
            String chunk0 = "流式草稿片段：".repeat(25);
            String chunk1 = "错误引用 [S99]。";
            onDelta.accept(chunk0);
            onDelta.accept(chunk1);
            return new LlmChatResult(chunk0 + chunk1, "stream-model", "stop",
                    LlmTokenUsage.known(90, 25, 115), "stream-cite", 60L, 12L);
        });
        AgentTask badCite = taskApplication.createTask(new CreateAgentTaskCommand(
                USER_ID, AGENT_ID, "v13b-bad-cite", "Bad citation"));
        taskRunner.run(badCite.getId());
        PublicTaskTraceResponse citeTrace = traceQueryService.findOwnedPublicTrace(USER_ID, badCite.getId());
        assertThat(citeTrace.task().status()).isEqualTo("FAILED");
        assertThat(citeTrace.task().errorCode()).isEqualTo("AGENT_INVALID_CITATION");
        assertThat(citeTrace.task().finalAnswer()).isNull();
        assertThat(citeTrace.task().citations()).isEmpty();
        assertThat(citeTrace.events().stream().filter(e -> "ANSWER_CHUNK".equals(e.eventType())).count())
                .isGreaterThanOrEqualTo(1);

        // 2) Upstream stream interruption mid-response -> LLM_STREAM_INTERRUPTED
        when(llmGateway.streamChat(any(LlmChatRequest.class), any())).thenAnswer(inv -> {
            Consumer<String> onDelta = inv.getArgument(1);
            onDelta.accept("部分流式内容：".repeat(20));
            throw new LlmGatewayException(LlmFailureType.STREAM_INTERRUPTED,
                    "LLM response stream was interrupted before completion",
                    new LlmFailureMetadata("stream-model", null, LlmTokenUsage.unknown(), "stream-err", 40L));
        });
        AgentTask interrupted = taskApplication.createTask(new CreateAgentTaskCommand(
                USER_ID, AGENT_ID, "v13b-stream-int", "Interrupted stream"));
        taskRunner.run(interrupted.getId());
        PublicTaskTraceResponse intTrace = traceQueryService.findOwnedPublicTrace(USER_ID, interrupted.getId());
        assertThat(intTrace.task().status()).isEqualTo("FAILED");
        assertThat(intTrace.task().errorCode()).isEqualTo("LLM_STREAM_INTERRUPTED");
        assertThat(intTrace.task().finalAnswer()).isNull();

        // 3) Mid-stream cancellation stops streaming and leaves final_answer = null
        AgentTask cancelTask = taskApplication.createTask(new CreateAgentTaskCommand(
                USER_ID, AGENT_ID, "v13b-stream-cancel", "Cancel mid-stream"));
        when(llmGateway.streamChat(any(LlmChatRequest.class), any())).thenAnswer(inv -> {
            Consumer<String> onDelta = inv.getArgument(1);
            onDelta.accept("取消前的草稿：".repeat(20));
            lifecycle.requestCancellation(USER_ID, cancelTask.getId());
            onDelta.accept("取消后的内容不应落盘：".repeat(20));
            return new LlmChatResult("unreachable", "stream-model", "stop",
                    LlmTokenUsage.known(90, 20, 110), "stream-cancel", 50L, 10L);
        });
        taskRunner.run(cancelTask.getId());
        PublicTaskTraceResponse cancelTrace = traceQueryService.findOwnedPublicTrace(USER_ID, cancelTask.getId());
        assertThat(cancelTrace.task().status()).isEqualTo("CANCELLED");
        assertThat(cancelTrace.task().finalAnswer()).isNull();
        assertThat(cancelTrace.events().stream()
                .filter(e -> "ANSWER_CHUNK".equals(e.eventType()))
                .map(e -> e.payload().path("text").asText())
                .reduce("", String::concat))
                .doesNotContain("取消后的内容不应落盘");
        assertThat(episodeQueryService.findOwnedEpisode(USER_ID, cancelTask.getId())
                .completeness().path("status").asText()).isEqualTo("COMPLETE");
    }
}
