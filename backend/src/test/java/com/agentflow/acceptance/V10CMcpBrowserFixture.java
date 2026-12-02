package com.agentflow.acceptance;

import com.agentflow.AgentFlowApplication;
import com.agentflow.agent.task.sse.TaskSseService;
import com.agentflow.infra.llm.LlmChatResult;
import com.agentflow.infra.llm.LlmGateway;
import com.agentflow.infra.llm.LlmTokenUsage;
import com.agentflow.knowledge.vector.ChunkVectorIdentityFactory;
import com.agentflow.knowledge.vector.EmbeddingGateway;
import com.agentflow.knowledge.vector.EmbeddingVector;
import com.agentflow.knowledge.vector.VectorDocumentScope;
import com.agentflow.knowledge.vector.VectorSearchHit;
import com.agentflow.knowledge.vector.VectorSearchRequest;
import com.agentflow.knowledge.vector.VectorStoreGateway;
import com.agentflow.knowledge.vector.VectorStoreRecord;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * V1.0-C test-source-only browser fixture. Real HTTP/JWT, MCP sync/audit, Agent binding,
 * snapshot execution, ToolRuntime/McpToolExecutor, SSE, Trace and PostgreSQL all run through
 * production code; only the LLM and vector boundaries are controlled. The second decision is
 * gated by a local release file so the browser can observe the live SSE timeline before the
 * run converges. Launch through scripts/v10c-browser-acceptance.sh against its fresh cluster.
 */
public final class V10CMcpBrowserFixture {
    // Intentionally exceed Number.MAX_SAFE_INTEGER to exercise browser ID preservation.
    public static final long ADMIN_USER = 510000000000000001L;
    public static final long NORMAL_USER = 510000000000000002L;
    public static final long KB_USER = 510000000000000020L;
    public static final long DOC_USER = 510000000000000021L;
    public static final long CHUNK_USER = 510000000000000022L;
    public static final String VECTOR_USER = "51000000-0000-0000-0000-000000000022";
    public static final long KB_ADMIN = 510000000000000010L;
    public static final long DOC_ADMIN = 510000000000000011L;
    public static final long CHUNK_ADMIN = 510000000000000012L;
    public static final String VECTOR_ADMIN = "51000000-0000-0000-0000-000000000012";
    public static final String CONTENT =
            "Payment timeout diagnosis requires verifying order_query and external MCP payment channel status.";
    public static final String ANSWER =
            "订单 order_1024 支付超时，已通过 BUILTIN order_query 与外部 MCP payment_channel_status_query"
                    + "（ALIPAY：DEGRADED）核实。[S1]";

    private V10CMcpBrowserFixture() { }

    public static void main(String[] args) {
        String url = System.getProperty("spring.datasource.url", "");
        if (!url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/agentflow_v10c_browser")) {
            throw new IllegalArgumentException(
                    "V10C fixture requires its disposable loopback agentflow_v10c_browser database");
        }
        String control = System.getProperty("v10c.control-dir", "");
        if (control.isBlank()) {
            throw new IllegalStateException("v10c.control-dir is required");
        }
        SpringApplication.run(new Class<?>[] {AgentFlowApplication.class, ControlledProviders.class}, args);
    }

    @TestConfiguration(proxyBeanMethods = false)
    public static class ControlledProviders {
        @Bean(destroyMethod = "shutdownNow")
        ScheduledExecutorService browserConnectionProbe(TaskSseService sse) {
            ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().daemon(true).name("v10c-browser-sse-probe").factory());
            scheduler.scheduleWithFixedDelay(() -> {
                try {
                    Files.writeString(controlDirectory().resolve("sse-active"),
                            Integer.toString(sse.activeConnectionCount()));
                } catch (java.io.IOException error) {
                    throw new IllegalStateException("V10C connection probe failed", error);
                }
            }, 0, 100, TimeUnit.MILLISECONDS);
            return scheduler;
        }

        @Bean
        @Primary
        LlmGateway browserLlm(ObjectMapper json) {
            return request -> {
                assertNoTransaction();
                try {
                    JsonNode payload = json.readTree(request.messages().getLast().content());
                    String content;
                    if (payload.has("answerPlan")) {
                        content = ANSWER;
                    } else {
                        JsonNode observations = payload.path("observations");
                        if (observations.isEmpty()) {
                            content = "{\"type\":\"CALL_TOOL\",\"toolCode\":\"order_query\","
                                    + "\"arguments\":{\"orderNo\":\"order_1024\"},"
                                    + "\"reason\":\"Verify order status\"}";
                        } else if (observations.size() == 1) {
                            String toolCode = findMcpPaymentTool(payload.path("availableTools"));
                            content = "{\"type\":\"CALL_TOOL\",\"toolCode\":\"" + toolCode + "\","
                                    + "\"arguments\":{\"channelCode\":\"ALIPAY\",\"windowMinutes\":30},"
                                    + "\"reason\":\"Verify payment channel status via MCP\"}";
                        } else {
                            Path control = controlDirectory();
                            Files.writeString(control.resolve("model-waiting"),
                                    payload.path("userTask").asText());
                            long deadline = System.nanoTime() + Duration.ofMinutes(4).toNanos();
                            while (!Files.exists(control.resolve("release-model"))) {
                                if (System.nanoTime() > deadline) {
                                    throw new IllegalStateException("V10C model gate timed out");
                                }
                                Thread.sleep(50);
                            }
                            content = "{\"type\":\"FINISH\",\"answerPlan\":\"Summarize order_1024 with "
                                    + "BUILTIN order_query, MCP channel status, and citation S1\"}";
                        }
                    }
                    return new LlmChatResult(content, "v10c-controlled-model", "stop",
                            LlmTokenUsage.known(12, 6, 18), "v10c-local-fixture", 1);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("V10C model call interrupted", interrupted);
                } catch (java.io.IOException error) {
                    throw new IllegalStateException("V10C model fixture failed", error);
                }
            };
        }

        @Bean
        @Primary
        EmbeddingGateway browserEmbeddings() {
            return request -> {
                assertNoTransaction();
                return new EmbeddingVector(Collections.nCopies(1024, 0.1f));
            };
        }

        @Bean
        @Primary
        VectorStoreGateway browserVectors() {
            return new VectorStoreGateway() {
                @Override public void upsert(VectorStoreRecord record) {
                    throw new UnsupportedOperationException("V10C does not upload or vectorize knowledge");
                }

                @Override public void deleteByDocumentScope(VectorDocumentScope scope) {
                    throw new UnsupportedOperationException("V10C does not delete knowledge");
                }

                @Override public List<VectorSearchHit> search(VectorSearchRequest request) {
                    assertNoTransaction();
                    String contentHash = ChunkVectorIdentityFactory.contentHash(CONTENT);
                    if (request.userId() == NORMAL_USER && request.documents().contains(
                            new VectorSearchRequest.DocumentGeneration(DOC_USER, 1))) {
                        return List.of(new VectorSearchHit(VECTOR_USER, CHUNK_USER, 0.92, contentHash));
                    }
                    if (request.userId() == ADMIN_USER && request.documents().contains(
                            new VectorSearchRequest.DocumentGeneration(DOC_ADMIN, 1))) {
                        return List.of(new VectorSearchHit(VECTOR_ADMIN, CHUNK_ADMIN, 0.92, contentHash));
                    }
                    return List.of();
                }
            };
        }

        @Bean
        ApplicationRunner seedBrowserFixture(JdbcTemplate jdbc, PasswordEncoder encoder) {
            return args -> {
                if (jdbc.queryForObject("SELECT COUNT(*) FROM app_user", Long.class) != 0L) {
                    throw new IllegalStateException("V10C fixture requires a fresh disposable database");
                }
                jdbc.update("""
                        INSERT INTO app_user(id,username,email,password_hash,display_name,role)
                        VALUES (?,?,?,?,?,'ADMIN')
                        """, ADMIN_USER, "v10c-admin", "v10c-admin@example.test",
                        encoder.encode("V10c-admin-test!"), "V10C Admin");
                jdbc.update("""
                        INSERT INTO app_user(id,username,email,password_hash,display_name,role)
                        VALUES (?,?,?,?,?,'USER')
                        """, NORMAL_USER, "v10c-user", "v10c-user@example.test",
                        encoder.encode("V10c-user-test!"), "V10C User");
                seedCorpus(jdbc, ADMIN_USER, KB_ADMIN, DOC_ADMIN, CHUNK_ADMIN, VECTOR_ADMIN,
                        "Admin payment knowledge", "v10c-admin");
                seedCorpus(jdbc, NORMAL_USER, KB_USER, DOC_USER, CHUNK_USER, VECTOR_USER,
                        "Payment MCP knowledge", "v10c-user");
                Files.writeString(controlDirectory().resolve("backend-ready"), "V10C");
                System.out.println("V10C_BROWSER_READY admin=" + ADMIN_USER + " user=" + NORMAL_USER);
            };
        }

        private static void seedCorpus(JdbcTemplate jdbc, long userId, long knowledgeBaseId,
                long documentId, long chunkId, String vectorId, String name, String objectKey) {
            jdbc.update("INSERT INTO knowledge_base(id,user_id,name) VALUES (?,?,?)",
                    knowledgeBaseId, userId, name);
            jdbc.update("""
                    INSERT INTO knowledge_document(id,user_id,knowledge_base_id,file_name,file_type,mime_type,
                      file_size,storage_bucket,storage_object_key,parse_status,vector_generation)
                    VALUES (?,?,?,'payment.txt','TXT','text/plain',100,'test',?,'COMPLETED',1)
                    """, documentId, userId, knowledgeBaseId, objectKey);
            jdbc.update("""
                    INSERT INTO knowledge_chunk(id,user_id,knowledge_base_id,document_id,chunk_index,content,
                      char_count,token_count,vectorization_status,content_hash,vector_id,vector_generation,
                      chunk_strategy_version)
                    VALUES (?,?,?,?,0,?,?,15,'COMPLETED',?,?,1,'structured-token-v1')
                    """, chunkId, userId, knowledgeBaseId, documentId, CONTENT, CONTENT.length(),
                    ChunkVectorIdentityFactory.contentHash(CONTENT), vectorId);
        }

        private static String findMcpPaymentTool(JsonNode availableTools) {
            for (JsonNode tool : availableTools) {
                String candidate = tool.path("toolCode").asText("");
                if (candidate.startsWith("mcp__") && candidate.contains("payment_channel_status_query")) {
                    return candidate;
                }
            }
            throw new IllegalStateException(
                    "V10C fixture could not find the enabled MCP payment_channel_status_query binding");
        }
    }

    private static Path controlDirectory() {
        String value = System.getProperty("v10c.control-dir");
        if (value == null || value.isBlank()) throw new IllegalStateException("v10c.control-dir is required");
        return Path.of(value);
    }

    private static void assertNoTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("External provider boundary must run outside a database transaction");
        }
    }
}
