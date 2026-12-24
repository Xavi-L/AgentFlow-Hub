package com.agentflow.agent.rag;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.when;

import com.agentflow.agent.task.execution.TaskRunner;
import com.agentflow.agent.task.model.AgentTask;
import com.agentflow.agent.task.service.AgentTaskApplicationService;
import com.agentflow.agent.task.service.CreateAgentTaskCommand;
import com.agentflow.agent.trace.TaskEpisodeQueryService;
import com.agentflow.agent.trace.TaskTraceQueryService;
import com.agentflow.agent.trace.dto.PublicTaskTraceResponse;
import com.agentflow.agent.trace.dto.TaskEpisodeResponse;
import com.agentflow.infra.llm.LlmChatResult;
import com.agentflow.infra.llm.LlmGateway;
import com.agentflow.infra.llm.LlmTokenUsage;
import com.agentflow.infra.rerank.HttpRerankGateway;
import com.agentflow.infra.rerank.RerankGateway;
import com.agentflow.infra.rerank.RerankProperties;
import com.agentflow.knowledge.model.KnowledgeChunk;
import com.agentflow.knowledge.vector.ChunkVectorIdentityFactory;
import com.agentflow.knowledge.vector.EmbeddingGateway;
import com.agentflow.knowledge.vector.EmbeddingVector;
import com.agentflow.knowledge.vector.VectorSearchHit;
import com.agentflow.knowledge.vector.VectorStoreGateway;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Real PostgreSQL 18 acceptance for V1.3-A: V29 pg_trgm/tsvector indexes, snapshot fence, RRF, Rerank & Trace. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@EnabledIfSystemProperty(named = "agentflow.postgres.integration", matches = "true")
class V13AHybridRagPostgresIntegrationTest {
    private static final long USER_ID = 93101L;
    private static final long OTHER_USER_ID = 93102L;
    private static final long KB_ID = 93110L;
    private static final long OTHER_KB_ID = 93111L;
    private static final long DOC_READY_ID = 93120L;
    private static final long DOC_DELETED_ID = 93121L;
    private static final long DOC_OTHER_USER_ID = 93122L;
    private static final long DOC_FUTURE_GEN_ID = 93123L;
    private static final long AGENT_ID = 93130L;

    @Autowired private JdbcTemplate jdbc;
    @Autowired private AgentTaskApplicationService taskApplication;
    @Autowired private TaskRunner taskRunner;
    @Autowired private TaskTraceQueryService traceQueryService;
    @Autowired private TaskEpisodeQueryService episodeQueryService;
    @Autowired private com.agentflow.knowledge.repository.KnowledgeChunkMapper chunkMapper;
    @Autowired private ObjectMapper objectMapper;

    @MockBean private LlmGateway llmGateway;
    @MockBean private EmbeddingGateway embeddingGateway;
    @MockBean private VectorStoreGateway vectorStoreGateway;
    @MockBean private com.agentflow.agent.task.dispatch.TaskDispatcher taskDispatcher;

    private KnowledgeChunk genericChunk;
    private KnowledgeChunk exactErrorCodeChunk;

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
        jdbc.update("DELETE FROM app_user WHERE id IN (?, ?)", USER_ID, OTHER_USER_ID);
        jdbc.update("""
                INSERT INTO app_user (id, username, email, password_hash, display_name, role, status)
                VALUES (?, 'v13a_user', 'v13a@example.test', 'hash', 'V13A User', 'USER', 'ACTIVE'),
                       (?, 'v13a_other', 'v13a_other@example.test', 'hash', 'Other User', 'USER', 'ACTIVE')
                """, USER_ID, OTHER_USER_ID);
        jdbc.update("""
                INSERT INTO knowledge_base (id, user_id, name, description, embedding_provider, embedding_model,
                    chunk_size, chunk_overlap, status)
                VALUES (?, ?, 'V13A KB', 'kb', 'dashscope', 'text-embedding-v4', 800, 120, 'ACTIVE'),
                       (?, ?, 'Other KB', 'kb', 'dashscope', 'text-embedding-v4', 800, 120, 'ACTIVE')
                """, KB_ID, USER_ID, OTHER_KB_ID, OTHER_USER_ID);

        // Live READY document gen=0 (enters snapshot)
        insertDocument(DOC_READY_ID, KB_ID, USER_ID, "payment-errors.md", "COMPLETED", 0, false);
        // Soft-deleted document containing the exact error code (MUST NEVER leak into lexical search)
        insertDocument(DOC_DELETED_ID, KB_ID, USER_ID, "deleted.md", "COMPLETED", 0, true);
        // Foreign owner document containing the exact error code (MUST NEVER leak)
        insertDocument(DOC_OTHER_USER_ID, OTHER_KB_ID, OTHER_USER_ID, "foreign.md", "COMPLETED", 0, false);
        // Document at gen=1 (we will also test snapshot gen=0 cannot see gen=1)
        insertDocument(DOC_FUTURE_GEN_ID, KB_ID, USER_ID, "future-gen.md", "COMPLETED", 1, false);

        genericChunk = insertChunk(93201L, DOC_READY_ID, KB_ID, USER_ID, 0, 0,
                "通用支付诊断说明：先查询订单状态，再核对支付流水与渠道状态。");
        exactErrorCodeChunk = insertChunk(93202L, DOC_READY_ID, KB_ID, USER_ID, 1, 0,
                "错误码 E_CHANNEL_429（规则编号 RULE_RETRY_07）：支付渠道限流，禁止立即重复扣款，需退避后核对对账单。");
        // Out-of-scope / deleted / foreign / future-gen chunks containing the exact same error code
        insertChunk(93203L, DOC_DELETED_ID, KB_ID, USER_ID, 0, 0,
                "DELETED SECRET E_CHANNEL_429 RULE_RETRY_07 must never leak.");
        insertChunk(93204L, DOC_OTHER_USER_ID, OTHER_KB_ID, OTHER_USER_ID, 0, 0,
                "FOREIGN OWNER E_CHANNEL_429 RULE_RETRY_07 must never leak.");
        insertChunk(93205L, DOC_FUTURE_GEN_ID, KB_ID, USER_ID, 0, 1,
                "GEN1 E_CHANNEL_429 RULE_RETRY_07 must not leak into gen0 snapshot.");

        jdbc.update("""
                INSERT INTO agent_app (id, user_id, name, description, system_prompt, model_provider,
                    model_name, temperature, top_p, max_steps, max_tool_calls, max_tokens,
                    timeout_seconds, retrieval_mode, status)
                VALUES (?, ?, 'V13A Hybrid Agent', 'desc', '你是支付诊断助手。', 'openai-compatible',
                    'controlled-model', 0.2, 0.8, 5, 2, 8000, 120, 'HYBRID_RRF', 'ACTIVE')
                """, AGENT_ID, USER_ID);
        jdbc.update("""
                INSERT INTO agent_knowledge_binding (id, user_id, agent_id, knowledge_base_id, priority)
                VALUES (93140, ?, ?, ?, 0)
                """, USER_ID, AGENT_ID, KB_ID);

        when(embeddingGateway.embed(any())).thenReturn(new EmbeddingVector(Collections.nCopies(1024, 0.25f)));
    }

    @Test
    void v29MigrationInstallsPgTrgmAndGinIndexesAndHybridRrfRecallsExactErrorCodeWithoutLeakingOutOfScopeDocs() {
        Integer trgmExt = jdbc.queryForObject(
                "SELECT count(*) FROM pg_extension WHERE extname = 'pg_trgm'", Integer.class);
        Integer ginIndexes = jdbc.queryForObject("""
                SELECT count(*) FROM pg_indexes
                WHERE tablename = 'knowledge_chunk'
                  AND indexname IN ('idx_knowledge_chunk_content_tsv', 'idx_knowledge_chunk_content_trgm')
                """, Integer.class);
        assertThat(trgmExt).isEqualTo(1);
        assertThat(ginIndexes).isEqualTo(2);

        // Simulate pure vector search missing the exact error-code chunk (returning only genericChunk).
        when(vectorStoreGateway.search(any())).thenReturn(List.of(
                new VectorSearchHit(genericChunk.getVectorId(), genericChunk.getId(), 0.72, genericChunk.getContentHash())
        ));
        // Freeze snapshot BEFORE inserting a brand new document into the KB.
        AgentTask task = taskApplication.createTask(new CreateAgentTaskCommand(
                USER_ID, AGENT_ID, "v13a-hybrid-1", "线上报错 E_CHANNEL_429 和 RULE_RETRY_07 应该怎么处理？"));

        // Insert a new READY document AFTER task snapshot creation — lexical search must NOT see it!
        long postSnapshotDocId = 93129L;
        insertDocument(postSnapshotDocId, KB_ID, USER_ID, "post-snapshot.md", "COMPLETED", 0, false);
        insertChunk(93209L, postSnapshotDocId, KB_ID, USER_ID, 0, 0,
                "POST SNAPSHOT E_CHANNEL_429 RULE_RETRY_07 must never leak.");
        // Reprocess DOC_FUTURE_GEN_ID from gen=1 to gen=2 — snapshot froze gen=1, so gen=2 must NOT leak!
        jdbc.update("DELETE FROM knowledge_chunk WHERE document_id = ?", DOC_FUTURE_GEN_ID);
        jdbc.update("UPDATE knowledge_document SET vector_generation = 2 WHERE id = ?", DOC_FUTURE_GEN_ID);
        insertChunk(93210L, DOC_FUTURE_GEN_ID, KB_ID, USER_ID, 0, 2,
                "REPLACED GEN2 E_CHANNEL_429 RULE_RETRY_07 must never leak.");

        when(llmGateway.chat(any())).thenReturn(
                new LlmChatResult("{\"type\":\"FINISH\",\"answerPlan\":\"Answer from hybrid evidence\"}",
                        "controlled-model", "stop", LlmTokenUsage.known(100, 20, 120), "req-1", 10L),
                new LlmChatResult("依据 [S1] 与 [S2]，E_CHANNEL_429 为渠道限流，须按 RULE_RETRY_07 退避核对。",
                        "controlled-model", "stop", LlmTokenUsage.known(120, 30, 150), "req-2", 12L)
        );

        taskRunner.run(task.getId());

        PublicTaskTraceResponse trace = traceQueryService.findOwnedPublicTrace(USER_ID, task.getId());
        assertThat(trace.task().status()).isEqualTo("COMPLETED");
        assertThat(trace.executionSnapshot().path("retrieval").path("retrievalMode").asText())
                .isEqualTo("HYBRID_RRF");
        assertThat(trace.executionSnapshot().path("retrieval").path("useRerank").asBoolean()).isFalse();

        var retrievals = trace.steps().stream().flatMap(s -> s.ragRetrievals().stream()).toList();
        assertThat(retrievals).hasSize(1);
        var rag = retrievals.getFirst();
        assertThat(rag.retrievalMode()).isEqualTo("HYBRID_RRF");
        assertThat(rag.vectorCandidateCount()).isEqualTo(1);
        assertThat(rag.lexicalCandidateCount()).isGreaterThanOrEqualTo(1);
        assertThat(rag.rerankApplied()).isFalse();
        assertThat(rag.rerankModel()).isNull();

        // Exact error-code chunk was recalled via PostgreSQL lexical search even though Qdrant missed it!
        // And NO deleted / foreign / post-snapshot / replaced-gen2 chunk leaked!
        assertThat(rag.hits()).extracting(PublicTaskTraceResponse.RagHit::chunkIdSnapshot)
                .contains(Long.toString(exactErrorCodeChunk.getId()), Long.toString(genericChunk.getId()))
                .doesNotContain("93203", "93204", "93205", "93209", "93210");

        var exactHit = rag.hits().stream()
                .filter(h -> h.chunkIdSnapshot().equals(Long.toString(exactErrorCodeChunk.getId())))
                .findFirst().orElseThrow();
        assertThat(exactHit.metadataSnapshot().get("vectorRank").isNull()).isTrue();
        assertThat(exactHit.metadataSnapshot().path("lexicalRank").asInt()).isEqualTo(1);
        assertThat(exactHit.metadataSnapshot().path("rrfScore").asDouble()).isGreaterThan(0.0);
        assertThat(exactHit.metadataSnapshot().has("rerankScore")).isFalse();

        TaskEpisodeResponse episode = episodeQueryService.findOwnedEpisode(USER_ID, task.getId());
        assertThat(episode.completeness().path("status").asText()).isEqualTo("COMPLETE");
    }

    @Test
    void hybridRrfRerankExercisesRealHttpRerankGatewayAgainstPostgreSqlLexicalAndVectorCandidates() throws Exception {
        HttpServer rerankServer = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        rerankServer.createContext("/rerank", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            var json = objectMapper.readTree(body);
            var docs = json.path("documents");
            int exactIdx = -1;
            int otherIdx = -1;
            for (int i = 0; i < docs.size(); i++) {
                if (docs.get(i).asText().contains("E_CHANNEL_429")) {
                    exactIdx = i;
                } else {
                    otherIdx = i;
                }
            }
            String resp = exactIdx >= 0 && otherIdx >= 0
                    ? String.format("{\"model\":\"test-rerank-v1\",\"results\":[{\"index\":%d,\"relevance_score\":0.99},{\"index\":%d,\"relevance_score\":0.11}]}",
                            exactIdx, otherIdx)
                    : "{\"model\":\"test-rerank-v1\",\"results\":[{\"index\":0,\"relevance_score\":0.95}]}";
            byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        rerankServer.start();
        try {
            RerankProperties props = new RerankProperties();
            props.getRerank().setEnabled(true);
            props.getRerank().setBaseUrl("http://127.0.0.1:" + rerankServer.getAddress().getPort());
            props.getRerank().setModel("test-rerank-v1");
            props.getRerank().setTimeout(Duration.ofSeconds(3));
            RerankGateway httpRerank = new HttpRerankGateway(props, objectMapper);
            SnapshotRagService directService = new SnapshotRagService(
                    chunkMapper, embeddingGateway, vectorStoreGateway, httpRerank, 20, 20);

            when(vectorStoreGateway.search(any())).thenReturn(List.of(
                    new VectorSearchHit(genericChunk.getVectorId(), genericChunk.getId(), 0.91, genericChunk.getContentHash())
            ));
            var snapshot = new com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot(
                    "agent-task-snapshot-v2",
                    new com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot.AgentSnapshot(
                            Long.toString(AGENT_ID), "prompt", "ACTIVE", 5, 2, 8000, 120),
                    new com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot.RuntimeSnapshot(
                            "agent-decision-json-v1", "agent-runtime-rules-v2", "test"),
                    new com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot.ChatModelSnapshot(
                            "openai-compatible-default", "openai-compatible", "controlled-model",
                            new java.math.BigDecimal("0.2"), new java.math.BigDecimal("0.8"), 32768, true),
                    new com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot.RetrievalSnapshot(
                            List.of(new com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot.KnowledgeBaseSnapshot(
                                    Long.toString(KB_ID),
                                    com.agentflow.agent.snapshot.AgentTaskSnapshotResolver.EMBEDDING_PROFILE_CODE,
                                    com.agentflow.agent.snapshot.AgentTaskSnapshotResolver.CHUNK_STRATEGY_VERSION,
                                    List.of(new com.agentflow.agent.snapshot.AgentTaskExecutionSnapshot.DocumentGenerationSnapshot(
                                            Long.toString(DOC_READY_ID), 0L)))),
                            5, new java.math.BigDecimal("0.2"), true, RetrievalMode.HYBRID_RRF_RERANK.name()),
                    List.of(),
                    null
            );
            var req = new com.agentflow.agent.task.execution.TaskExecutionRequest(
                    1L, USER_ID, AGENT_ID, "请解释 E_CHANNEL_429 和 RULE_RETRY_07",
                    snapshot, java.time.Instant.now().plusSeconds(60), () -> false);

            SnapshotRagResult result = directService.retrieve(req, () -> { });
            assertThat(result.retrievalMode()).isEqualTo("HYBRID_RRF_RERANK");
            assertThat(result.rerankApplied()).isTrue();
            assertThat(result.rerankModel()).isEqualTo("test-rerank-v1");
            // Rerank elevates exactErrorCodeChunk to rank #1!
            assertThat(result.hits()).hasSize(2);
            assertThat(result.hits().getFirst().chunkIdSnapshot()).isEqualTo(exactErrorCodeChunk.getId());
            assertThat(result.hits().getFirst().metadataSnapshot().path("rerankScore").asDouble()).isEqualTo(0.99);
        } finally {
            rerankServer.stop(0);
        }
    }

    private void insertDocument(long id, long kbId, long userId, String fileName,
            String parseStatus, long vectorGeneration, boolean deleted) {
        jdbc.update("""
                INSERT INTO knowledge_document (id, knowledge_base_id, user_id, file_name, file_type,
                    mime_type, file_size, storage_bucket, storage_object_key, parse_status, vector_generation, deleted_at)
                VALUES (?, ?, ?, ?, 'MD', 'text/markdown', 128, 'local-fs', ?, ?, ?, ?)
                """, id, kbId, userId, fileName, "v13a/" + id + "/" + fileName,
                parseStatus, vectorGeneration, deleted ? java.time.OffsetDateTime.now() : null);
    }

    private KnowledgeChunk insertChunk(long id, long docId, long kbId, long userId,
            int chunkIndex, long vectorGeneration, String content) {
        KnowledgeChunk chunk = new KnowledgeChunk();
        chunk.setId(id);
        chunk.setDocumentId(docId);
        chunk.setKnowledgeBaseId(kbId);
        chunk.setUserId(userId);
        chunk.setChunkIndex(chunkIndex);
        chunk.setVectorGeneration(vectorGeneration);
        chunk.setChunkStrategyVersion("structured-token-v1");
        chunk.setVectorizationStatus("COMPLETED");
        chunk.setContent(content);
        var identity = ChunkVectorIdentityFactory.create(chunk);
        chunk.setContentHash(identity.contentHash());
        chunk.setVectorId(identity.vectorId());
        jdbc.update("""
                INSERT INTO knowledge_chunk (id, document_id, knowledge_base_id, user_id, chunk_index,
                    content, token_count, char_count, content_hash, vector_id, vector_generation,
                    vectorization_status, chunk_strategy_version)
                VALUES (?, ?, ?, ?, ?, ?, 32, ?, ?, ?, ?, 'COMPLETED', 'structured-token-v1')
                """, id, docId, kbId, userId, chunkIndex, content, content.length(),
                chunk.getContentHash(), chunk.getVectorId(), vectorGeneration);
        return chunk;
    }
}
