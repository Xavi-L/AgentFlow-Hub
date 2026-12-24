package com.agentflow.acceptance;

import com.agentflow.AgentFlowApplication;
import com.agentflow.infra.llm.LlmChatRequest;
import com.agentflow.infra.llm.LlmChatResult;
import com.agentflow.infra.llm.LlmGateway;
import com.agentflow.infra.llm.LlmTokenUsage;
import com.agentflow.knowledge.vector.ChunkVectorIdentityFactory;
import com.agentflow.knowledge.vector.EmbeddingGateway;
import com.agentflow.knowledge.vector.EmbeddingRequest;
import com.agentflow.knowledge.vector.EmbeddingVector;
import com.agentflow.knowledge.vector.VectorDocumentScope;
import com.agentflow.knowledge.vector.VectorSearchHit;
import com.agentflow.knowledge.vector.VectorSearchRequest;
import com.agentflow.knowledge.vector.VectorStoreGateway;
import com.agentflow.knowledge.vector.VectorStoreRecord;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Controlled acceptance fixture for V1.3-B real-browser streaming E2E.
 * Emits paced streaming chunks so real Playwright Chromium can observe live progressive rendering,
 * mid-stream network disconnect/reconnect cursor resume, mid-stream reload, citation failure draft discard,
 * and mid-stream user cancellation.
 */
@TestConfiguration
public class V13BStreamingAcceptanceFixture {

    public static void main(String[] args) {
        SpringApplication.run(
                new Class<?>[] { AgentFlowApplication.class, V13BStreamingAcceptanceFixture.class },
                args
        );
    }

    @Bean
    @Primary
    public EmbeddingGateway controlledEmbeddingGateway() {
        return (EmbeddingRequest request) -> {
            List<Float> values = new ArrayList<>(1024);
            values.add(1.0f);
            for (int i = 1; i < 1024; i++) {
                values.add(0.0f);
            }
            return new EmbeddingVector(values);
        };
    }

    @Bean
    @Primary
    public VectorStoreGateway controlledVectorStoreGateway(JdbcTemplate jdbc) {
        return new VectorStoreGateway() {
            @Override
            public void upsert(VectorStoreRecord record) {
            }

            @Override
            public void deleteByDocumentScope(VectorDocumentScope scope) {
            }

            @Override
            public List<VectorSearchHit> search(VectorSearchRequest request) {
                return jdbc.query("""
                        SELECT vector_id, id, content
                        FROM knowledge_chunk
                        WHERE user_id = ? AND knowledge_base_id = ? AND vectorization_status = 'COMPLETED'
                        ORDER BY chunk_index ASC
                        LIMIT ?
                        """, (rs, idx) -> new VectorSearchHit(
                        rs.getString("vector_id"),
                        rs.getLong("id"),
                        0.95d,
                        ChunkVectorIdentityFactory.contentHash(rs.getString("content"))
                ), request.userId(), request.knowledgeBaseId(), request.limit());
            }
        };
    }

    @Bean
    @Primary
    public LlmGateway controlledStreamingLlmGateway() {
        ObjectMapper json = new ObjectMapper();
        return new LlmGateway() {
            @Override
            public LlmChatResult chat(LlmChatRequest request) {
                return new LlmChatResult(
                        "{\"type\":\"FINISH\",\"answerPlan\":\"Stream diagnostic conclusion with [S1]\"}",
                        "v13b-stream-model",
                        "stop",
                        LlmTokenUsage.known(110, 22, 132),
                        "v13b-dec",
                        10L
                );
            }

            @Override
            public LlmChatResult streamChat(LlmChatRequest request, Consumer<String> onDelta) {
                String userPayload = request.messages().getLast().content();
                JsonNode payload;
                try {
                    payload = json.readTree(userPayload);
                } catch (Exception ex) {
                    throw new IllegalStateException("Expected JSON user payload", ex);
                }
                String taskText = payload.path("userTask").asText("");
                long started = System.nanoTime();
                List<String> parts;
                long pauseMs;
                if (taskText.contains("[SCENARIO:BAD_CITATION]")) {
                    parts = List.of(
                            "BAD_CITE_PART_1：正在分析支付错误码并输出初步诊断草稿。" + "细节说明。".repeat(20) + "\n",
                            "BAD_CITE_PART_2：错误引用未授权来源 [S99]，预期流结束后校验失败。"
                    );
                    pauseMs = 900L;
                } else if (taskText.contains("[SCENARIO:CANCEL_STREAM]")) {
                    parts = List.of(
                            "CANCEL_PART_1：已开始流式生成草稿片段，等待用户点击取消。" + "流式分析中。".repeat(20) + "\n",
                            "CANCEL_PART_2：等待窗口 1。",
                            "CANCEL_PART_3：等待窗口 2。",
                            "CANCEL_PART_4：等待窗口 3。",
                            "CANCEL_PART_5：等待窗口 4。",
                            "CANCEL_PART_6：不应到达的结尾 [S1]。"
                    );
                    pauseMs = 800L;
                } else if (taskText.contains("[SCENARIO:RECONNECT]") || taskText.contains("[SCENARIO:RELOAD]")) {
                    parts = List.of(
                            "STREAM_CHUNK_0：第一段流式证据核验（E_PAY_TIMEOUT）。" + "核对渠道状态。".repeat(16) + "\n",
                            "STREAM_CHUNK_1：第二段流式补发内容（断线/刷新后无缝衔接）。" + "核对对账单。".repeat(16) + "\n",
                            "STREAM_CHUNK_2：第三段权威收口结论，严格依据 [S1] 完成诊断。"
                    );
                    pauseMs = 1100L;
                } else {
                    parts = List.of(
                            "PROGRESSIVE_ALPHA：第一批流式增量已到达。" + "支付网关响应超时详情。".repeat(16) + "\n",
                            "PROGRESSIVE_BETA：第二批流式增量已追加。" + "渠道扣款状态为未知。".repeat(16) + "\n",
                            "PROGRESSIVE_GAMMA：最终校验结论依据 [S1] 完成。"
                    );
                    pauseMs = 700L;
                }

                StringBuilder full = new StringBuilder();
                Long ttft = null;
                for (int i = 0; i < parts.size(); i++) {
                    if (i > 0) {
                        sleep(pauseMs);
                    } else {
                        sleep(80L);
                    }
                    String part = parts.get(i);
                    if (ttft == null) {
                        ttft = Math.max(1L, (System.nanoTime() - started) / 1_000_000L);
                    }
                    full.append(part);
                    onDelta.accept(part);
                }
                long latencyMs = Math.max(ttft == null ? 1L : ttft, (System.nanoTime() - started) / 1_000_000L);
                return new LlmChatResult(
                        full.toString(),
                        "v13b-stream-model",
                        "stop",
                        LlmTokenUsage.known(180, 64, 244),
                        "v13b-stream-final",
                        latencyMs,
                        ttft
                );
            }
        };
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }
}
