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
 * V1.1-B test-source-only browser fixture. Runs real PostgreSQL 18 (V1-V26), HTTP/JWT,
 * AgentConversationController, AgentTaskController, TaskSnapshotAgentExecutor, ToolRuntime
 * (order_query), SSE and Trace; only the LLM and vector edges are controlled so browser E2E
 * deterministically verifies the two-turn clarification loop, live busy guard, refresh recovery,
 * Trace projection and archive guard.
 */
public final class V11BConversationBrowserFixture {
    // Exceed Number.MAX_SAFE_INTEGER to verify browser decimal string preservation.
    public static final long USER_ID = 520000000000000002L;
    public static final long KB_ID = 520000000000000020L;
    public static final long DOC_ID = 520000000000000021L;
    public static final long CHUNK_ID = 520000000000000022L;
    public static final long AGENT_ID = 520000000000000030L;
    public static final long ORDER_TOOL_ID = 270000000000000001L;
    public static final String VECTOR_ID = "52000000-0000-0000-0000-000000000022";
    public static final String CONTENT =
            "Payment failure diagnosis requires confirming orderNo from the user and calling order_query before concluding.";
    public static final String TURN1_ANSWER =
            "当前缺少订单号，无法定位支付失败原因 [S1]。请补充需要排查的订单号（例如 order_1024）。";
    public static final String TURN2_ANSWER =
            "已结合上轮会话上下文调用 order_query 核查订单 order_1024，结合排查手册 [S1] 确认存在支付失败记录，建议核查渠道回调状态。";

    private V11BConversationBrowserFixture() { }

    public static void main(String[] args) {
        String url = System.getProperty("spring.datasource.url", "");
        if (!url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/agentflow_v11b_browser")) {
            throw new IllegalArgumentException(
                    "V11B fixture requires its disposable loopback agentflow_v11b_browser database");
        }
        String control = System.getProperty("v11b.control-dir", "");
        if (control.isBlank()) {
            throw new IllegalStateException("v11b.control-dir is required");
        }
        SpringApplication.run(new Class<?>[] {AgentFlowApplication.class, ControlledProviders.class}, args);
    }

    @TestConfiguration(proxyBeanMethods = false)
    public static class ControlledProviders {
        @Bean(destroyMethod = "shutdownNow")
        ScheduledExecutorService browserConnectionProbe(TaskSseService sse) {
            ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().daemon(true).name("v11b-browser-sse-probe").factory());
            scheduler.scheduleWithFixedDelay(() -> {
                try {
                    Files.writeString(controlDirectory().resolve("sse-active"),
                            Integer.toString(sse.activeConnectionCount()));
                } catch (java.io.IOException error) {
                    throw new IllegalStateException("V11B connection probe failed", error);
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
                    String userTask = payload.path("userTask").asText("");
                    JsonNode historyTurns = payload.path("conversationHistory").path("turns");
                    JsonNode observations = payload.path("observations");
                    String content;
                    if (payload.has("answerPlan")) {
                        if (observations.isArray() && !observations.isEmpty()) {
                            content = TURN2_ANSWER;
                        } else {
                            content = TURN1_ANSWER;
                        }
                    } else if ("order_1024".equals(userTask)
                            && historyTurns.isArray() && historyTurns.size() == 1
                            && observations.isEmpty()) {
                        Path control = controlDirectory();
                        Files.writeString(control.resolve("turn2-waiting"), userTask);
                        long deadline = System.nanoTime() + Duration.ofMinutes(3).toNanos();
                        while (!Files.exists(control.resolve("release-turn2"))) {
                            if (System.nanoTime() > deadline) {
                                throw new IllegalStateException("V11B turn2 release gate timed out");
                            }
                            Thread.sleep(50);
                        }
                        content = "{\"type\":\"CALL_TOOL\",\"toolCode\":\"order_query\","
                                + "\"arguments\":{\"orderNo\":\"order_1024\"},"
                                + "\"reason\":\"Lookup order_1024 clarified in turn 2\"}";
                    } else {
                        content = "{\"type\":\"FINISH\",\"answerPlan\":\"Produce grounded response for current turn\"}";
                    }
                    return new LlmChatResult(content, "v11b-controlled-model", "stop",
                            LlmTokenUsage.known(24, 12, 36), "v11b-local-fixture", 1);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("V11B model call interrupted", interrupted);
                } catch (java.io.IOException error) {
                    throw new IllegalStateException("V11B model fixture failed", error);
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
                    throw new UnsupportedOperationException("V11B browser fixture does not upload knowledge");
                }

                @Override public void deleteByDocumentScope(VectorDocumentScope scope) {
                    throw new UnsupportedOperationException("V11B browser fixture does not delete knowledge");
                }

                @Override public List<VectorSearchHit> search(VectorSearchRequest request) {
                    assertNoTransaction();
                    if (request.userId() == USER_ID && request.documents().contains(
                            new VectorSearchRequest.DocumentGeneration(DOC_ID, 1))) {
                        return List.of(new VectorSearchHit(
                                VECTOR_ID,
                                CHUNK_ID,
                                0.93,
                                ChunkVectorIdentityFactory.contentHash(CONTENT)
                        ));
                    }
                    return List.of();
                }
            };
        }

        @Bean
        ApplicationRunner seedBrowserFixture(JdbcTemplate jdbc, PasswordEncoder encoder) {
            return args -> {
                if (jdbc.queryForObject("SELECT COUNT(*) FROM app_user", Long.class) != 0L) {
                    throw new IllegalStateException("V11B fixture requires a fresh disposable database");
                }
                jdbc.update("""
                        INSERT INTO app_user(id,username,email,password_hash,display_name,role)
                        VALUES (?,?,?,?,?,'USER')
                        """, USER_ID, "v11b-user", "v11b-user@example.test",
                        encoder.encode("V11b-user-test!"), "V11B User");
                jdbc.update("INSERT INTO knowledge_base(id,user_id,name) VALUES (?,?,?)",
                        KB_ID, USER_ID, "支付排查知识库");
                jdbc.update("""
                        INSERT INTO knowledge_document(id,user_id,knowledge_base_id,file_name,file_type,mime_type,
                          file_size,storage_bucket,storage_object_key,parse_status,vector_generation)
                        VALUES (?,?,?,'payment-guide.md','MD','text/markdown',128,'test','v11b-guide','COMPLETED',1)
                        """, DOC_ID, USER_ID, KB_ID);
                jdbc.update("""
                        INSERT INTO knowledge_chunk(id,user_id,knowledge_base_id,document_id,chunk_index,content,
                          char_count,token_count,vectorization_status,content_hash,vector_id,vector_generation,
                          chunk_strategy_version)
                        VALUES (?,?,?,?,0,?,?,18,'COMPLETED',?,?,1,'structured-token-v1')
                        """, CHUNK_ID, USER_ID, KB_ID, DOC_ID, CONTENT, CONTENT.length(),
                        ChunkVectorIdentityFactory.contentHash(CONTENT), VECTOR_ID);
                jdbc.update("""
                        INSERT INTO agent_app(id,user_id,name,description,system_prompt,model_provider,model_name,
                          temperature,top_p,max_steps,max_tool_calls,max_tokens,timeout_seconds,status)
                        VALUES (?,?,?,'V1.1-B browser conversation diagnostic agent',
                          '你是支付故障排查助手。缺少订单号时必须先澄清追问；收到订单号后调用 order_query 排查。',
                          'openai-compatible','v11b-controlled-model',0.2,0.8,6,4,16000,120,'ACTIVE')
                        """, AGENT_ID, USER_ID, "支付故障诊断助手");
                jdbc.update("""
                        INSERT INTO agent_knowledge_binding(id,user_id,agent_id,knowledge_base_id,priority)
                        VALUES (520000000000000031, ?, ?, ?, 0)
                        """, USER_ID, AGENT_ID, KB_ID);
                jdbc.update("""
                        INSERT INTO agent_tool_binding(id,user_id,agent_id,tool_id,enabled,priority)
                        VALUES (520000000000000032, ?, ?, ?, true, 0)
                        """, USER_ID, AGENT_ID, ORDER_TOOL_ID);
                Files.writeString(controlDirectory().resolve("backend-ready"), "V11B");
                System.out.println("V11B_BROWSER_READY user=" + USER_ID + " agent=" + AGENT_ID);
            };
        }
    }

    private static Path controlDirectory() {
        String value = System.getProperty("v11b.control-dir");
        if (value == null || value.isBlank()) throw new IllegalStateException("v11b.control-dir is required");
        return Path.of(value);
    }

    private static void assertNoTransaction() {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("External provider boundary must run outside a database transaction");
        }
    }
}
