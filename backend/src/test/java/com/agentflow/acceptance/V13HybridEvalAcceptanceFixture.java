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
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Controlled acceptance fixture for V1.3-A V0.3 Evaluation CLI comparison:
 * VECTOR_ONLY vs HYBRID_RRF vs HYBRID_RRF_RERANK.
 *
 * Production PostgreSQL 18 (V29 pg_trgm/tsvector), AgentConfigVersion, SnapshotRagService,
 * HttpRerankGateway (real HTTP call to local rerank stub), Trace, and Episode run unchanged.
 * The controlled vector store simulates coarse semantic topic matching (strong on general
 * prose, weaker on exact error/channel codes) so Hybrid RRF and Rerank effects are measured
 * reproducibly through official scripts/evaluation.py run|report|compare.
 */
@TestConfiguration
public class V13HybridEvalAcceptanceFixture {

    public static void main(String[] args) {
        SpringApplication.run(
                new Class<?>[] { AgentFlowApplication.class, V13HybridEvalAcceptanceFixture.class },
                args
        );
    }

    @Bean
    @Primary
    public EmbeddingGateway controlledEmbeddingGateway() {
        return (EmbeddingRequest request) -> {
            List<Float> values = new ArrayList<>(1024);
            String lower = request.content().toLowerCase(Locale.ROOT);
            values.add(lower.contains("支付") || lower.contains("payment") ? 0.9f : 0.4f);
            values.add(lower.contains("退款") || lower.contains("refund") ? 0.9f : 0.2f);
            values.add(lower.contains("风控") || lower.contains("risk") ? 0.9f : 0.2f);
            values.add(lower.contains("限流") || lower.contains("channel") ? 0.9f : 0.2f);
            while (values.size() < 1024) {
                values.add(0.01f);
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
                // Chunks live authoritatively in PostgreSQL 18.
            }

            @Override
            public void deleteByDocumentScope(VectorDocumentScope scope) {
            }

            @Override
            public List<VectorSearchHit> search(VectorSearchRequest request) {
                // Coarse semantic ranking: general overview documents always score higher than
                // rare code-specific documents in vector-only retrieval, modeling exact-term recall gaps.
                List<VectorSearchHit> all = jdbc.query("""
                        SELECT kc.vector_id, kc.id, kc.content, kd.file_name
                        FROM knowledge_chunk kc
                        JOIN knowledge_document kd ON kd.id = kc.document_id
                        WHERE kc.user_id = ?
                          AND kc.knowledge_base_id = ?
                          AND kc.vectorization_status = 'COMPLETED'
                          AND kd.deleted_at IS NULL
                        ORDER BY kc.id ASC
                        """, (rs, idx) -> {
                    String fileName = rs.getString("file_name");
                    String content = rs.getString("content");
                    double score = coarseSemanticScore(fileName, content, request.vector());
                    return new VectorSearchHit(
                            rs.getString("vector_id"),
                            rs.getLong("id"),
                            score,
                            ChunkVectorIdentityFactory.contentHash(content)
                    );
                }, request.userId(), request.knowledgeBaseId());
                return all.stream()
                        .sorted(Comparator.comparingDouble(VectorSearchHit::score).reversed()
                                .thenComparingLong(VectorSearchHit::chunkId))
                        .limit(request.limit())
                        .toList();
            }
        };
    }

    private static double coarseSemanticScore(String fileName, String content, EmbeddingVector query) {
        // Overview docs are semantically broad and score high in coarse vector space (~0.82-0.88).
        if (fileName.startsWith("overview-")) {
            int variant = Math.abs(fileName.hashCode()) % 5;
            return 0.88 - variant * 0.01;
        }
        // Specialized error-code/rule docs sit slightly below overview docs in pure vector space (~0.52-0.66)
        // when the query relies primarily on exact identifiers.
        float pay = query.values().get(0);
        float refund = query.values().get(1);
        float risk = query.values().get(2);
        double base = 0.56;
        if (content.contains("退款") && refund > 0.5f) base += 0.08;
        if (content.contains("风控") && risk > 0.5f) base += 0.08;
        if (content.contains("支付") && pay > 0.5f) base += 0.04;
        return Math.min(0.74, base);
    }

    @Bean
    @Primary
    public LlmGateway controlledLlmGateway() {
        ObjectMapper json = new ObjectMapper();
        return (LlmChatRequest request) -> {
            String userPayload = request.messages().getLast().content();
            JsonNode payload;
            try {
                payload = json.readTree(userPayload);
            } catch (Exception ex) {
                throw new IllegalStateException("Controlled fixture expects a JSON user payload", ex);
            }
            if (!payload.has("answerPlan")) {
                return new LlmChatResult(
                        "{\"type\":\"FINISH\",\"answerPlan\":\"Synthesize answer from retrieved knowledge\"}",
                        "v13a-controlled-model",
                        "stop",
                        LlmTokenUsage.known(120, 24, 144),
                        "v13a-dec",
                        8L
                );
            }
            JsonNode citationIds = payload.path("citationIds");
            String firstCite = citationIds.isArray() && !citationIds.isEmpty()
                    ? "[" + citationIds.get(0).asText() + "]"
                    : "";
            String answer = firstCite.isEmpty()
                    ? "当前未检索到可用知识库依据，请补充错误码或排查上下文。"
                    : "根据已检索到的规范依据 " + firstCite + "，请按对应错误码规则执行排查与核对。";
            return new LlmChatResult(
                    answer,
                    "v13a-controlled-model",
                    "stop",
                    LlmTokenUsage.known(180, 42, 222),
                    "v13a-final",
                    12L
            );
        };
    }
}
