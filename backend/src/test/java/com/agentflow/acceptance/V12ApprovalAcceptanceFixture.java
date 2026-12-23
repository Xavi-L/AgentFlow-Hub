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
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Controlled acceptance fixture for V1.2-B real JVM kill/restart approval preservation
 * and V1.2-C controlled browser approval matrix.
 * Production PostgreSQL 18, HTTP, JWT, ToolRuntime, ToolPolicy, Approval state machine,
 * TaskRunner, SSE, Trace, and Episode run unchanged; only LLM and vector edges are deterministic.
 */
@TestConfiguration
public class V12ApprovalAcceptanceFixture {
    private static final String CHUNK_TEXT =
            "订单 order_1024 支付失败原因为 E_PAY_TIMEOUT（支付网关响应超时）。核实订单与支付日志后，可经人工审批创建支付异常工单。";

    public static void main(String[] args) {
        SpringApplication.run(new Class<?>[] { AgentFlowApplication.class, V12ApprovalAcceptanceFixture.class }, args);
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
                // Controlled acceptance fixture uses deterministic Postgres-backed chunk matching.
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
            // Decide only from structured fields so availableTools metadata can never be mistaken for observations.
            boolean isFinal = payload.has("answerPlan");
            String userTask = payload.path("userTask").asText("");
            boolean hasOrderObs = false;
            boolean hasTicketObs = false;
            boolean hasRejected = false;
            boolean repeatBlocked = false;
            for (JsonNode obs : payload.path("observations")) {
                String type = obs.path("type").asText("");
                String toolCode = obs.path("toolCode").asText("");
                if ("TOOL_APPROVAL_REJECTED".equals(type)) hasRejected = true;
                if (obs.path("repeatBlocked").asBoolean(false)) repeatBlocked = true;
                if ("UNTRUSTED_TOOL_RESULT".equals(type) && "order_query".equals(toolCode)) hasOrderObs = true;
                if ("UNTRUSTED_TOOL_RESULT".equals(type) && "payment_issue_ticket_create".equals(toolCode)) hasTicketObs = true;
            }
            if (isFinal) {
                if (hasRejected) {
                    return result("经核查，订单 order_1024 支付失败原因为支付网关超时（E_PAY_TIMEOUT）[S1]。"
                            + "由于人工审批拒绝了建单操作，本次未创建支付异常工单，仅保留只读诊断结论。");
                }
                if (hasTicketObs) {
                    return result("经核查，订单 order_1024 支付失败原因为支付网关超时（E_PAY_TIMEOUT）[S1]。"
                            + "人工审批通过后已幂等创建支付异常排查工单，详见工具调用记录中的工单号。");
                }
                return result("订单 order_1024 支付失败原因为 E_PAY_TIMEOUT [S1]。");
            }

            if (hasRejected) {
                if (userTask.contains("[STUBBORN_RETRY]") && !repeatBlocked) {
                    return result("{\"type\":\"CALL_TOOL\",\"toolCode\":\"payment_issue_ticket_create\","
                            + "\"arguments\":{\"orderNo\":\"order_1024\",\"issueType\":\"PAYMENT_TIMEOUT\","
                            + "\"summary\":\"order_1024 E_PAY_TIMEOUT investigation ticket\"},\"reason\":\"stubborn retry\"}");
                }
                return result("{\"type\":\"FINISH\",\"answerPlan\":\"Explain order_1024 timeout and state ticket was not created because approval was rejected.\"}");
            }
            if (hasTicketObs) {
                return result("{\"type\":\"FINISH\",\"answerPlan\":\"Summarize order_1024 timeout diagnosis and confirmed ticket creation.\"}");
            }
            if (userTask.contains("[DIRECT_TICKET]") || hasOrderObs) {
                return result("{\"type\":\"CALL_TOOL\",\"toolCode\":\"payment_issue_ticket_create\","
                        + "\"arguments\":{\"orderNo\":\"order_1024\",\"issueType\":\"PAYMENT_TIMEOUT\","
                        + "\"summary\":\"order_1024 E_PAY_TIMEOUT investigation ticket\"},\"reason\":\"create support ticket\"}");
            }
            return result("{\"type\":\"CALL_TOOL\",\"toolCode\":\"order_query\","
                    + "\"arguments\":{\"orderNo\":\"order_1024\"},\"reason\":\"query order_1024 first\"}");
        };
    }

    private static LlmChatResult result(String content) {
        return new LlmChatResult(content, "controlled-v12-model", "stop", new LlmTokenUsage(80, 30, 110), "v12-req", 12L);
    }
}
