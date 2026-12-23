package com.agentflow.agent.trace;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verifyNoInteractions;

import com.agentflow.agent.configversion.ConfigCanonicalJson;
import com.agentflow.agent.task.dto.SafeTaskPayloadProjector;
import com.agentflow.agent.trace.dto.TaskEpisodeResponse;
import com.agentflow.infra.llm.LlmGateway;
import com.agentflow.knowledge.vector.EmbeddingGateway;
import com.agentflow.knowledge.vector.VectorStoreGateway;
import com.agentflow.tool.ToolRuntime;
import com.agentflow.user.model.AppUser;
import com.agentflow.user.security.JwtService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Real PostgreSQL + JWT HTTP. Synthetic historical rows, never REAL_PROVIDER evidence. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@EnabledIfSystemProperty(named = "agentflow.postgres.integration", matches = "true")
class V03BEpisodePostgresIntegrationTest {
    private static final long OWNER = 33001, OTHER = 33002, AGENT = 33003, TASK = 33004;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private TestRestTemplate http;
    @Autowired private JwtService jwt;
    @Autowired private ObjectMapper json;
    @Autowired private SafeTaskPayloadProjector payloads;
    @Autowired private TaskEpisodeQueryService episodes;
    @Autowired private PlatformTransactionManager transactionManager;
    @SpyBean private TaskTraceQueryService traces;
    @MockBean private LlmGateway llm;
    @MockBean private EmbeddingGateway embeddings;
    @MockBean private VectorStoreGateway vectors;
    @MockBean private ToolRuntime tools;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", () -> System.getProperty("agentflow.postgres.url"));
        r.add("spring.datasource.username", () -> System.getProperty("agentflow.postgres.user"));
        r.add("spring.datasource.password", () -> System.getProperty("agentflow.postgres.password", ""));
        r.add("spring.datasource.hikari.maximum-pool-size", () -> "8");
        r.add("mybatis-plus.configuration.log-impl", () -> "org.apache.ibatis.logging.nologging.NoLoggingImpl");
        r.add("logging.level.com.agentflow", () -> "WARN");
        r.add("agentflow.task.execution.mode", () -> "unavailable");
        r.add("agentflow.security.jwt.secret-base64", () -> "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=");
    }

    @BeforeEach
    void setup() {
        reset(traces, llm, embeddings, vectors, tools);
        for (String table : List.of("demo_support_ticket", "approval_request", "policy_check_log", "tool_call_log", "rag_retrieval_hit", "rag_retrieval_log", "llm_call_log",
                "agent_step", "agent_task_event", "agent_task", "agent_config_version", "agent_tool_binding",
                "agent_knowledge_binding", "knowledge_document_reprocess_task", "knowledge_document_deletion_task",
                "knowledge_chunk", "knowledge_document", "knowledge_base", "agent_app", "app_user")) {
            jdbc.update("DELETE FROM " + table);
        }
        jdbc.update("""
                INSERT INTO app_user(id,username,email,password_hash,display_name) VALUES
                (?,'episode-owner','episode-owner@example.test','hash','Owner'),
                (?,'episode-other','episode-other@example.test','hash','Other')
                """, OWNER, OTHER);
        jdbc.update("""
                INSERT INTO agent_app(id,user_id,name,system_prompt,model_provider,model_name,
                max_steps,max_tool_calls,max_tokens,timeout_seconds)
                VALUES (?,?,'Current agent','Current prompt must not replace history','controlled','current-model',6,4,8000,120)
                """, AGENT, OWNER);
        jdbc.update("""
                INSERT INTO agent_task(id,user_id,agent_id,client_request_id,request_fingerprint,status,termination_reason,
                user_input,execution_snapshot,max_decision_turns,max_tool_calls,max_total_tokens,reserved_final_tokens,
                final_answer,started_at,completed_at,last_event_sequence,created_at,updated_at,input_tokens,output_tokens,
                total_tokens,token_usage_quality)
                VALUES (?,?,?,'episode-fixed',repeat('a',64),'COMPLETED','ANSWERED','Original question',
                '{"snapshotVersion":"agent-execution-v1","agent":{"systemPrompt":"Historical prompt"},
                "chatModel":{"provider":"controlled","model":"historical-model"},"apiKey":"fixture-secret"}',
                6,4,8000,1000,'Historical answer','2026-09-11T00:00:01Z','2026-09-11T00:00:02Z',2,
                '2026-09-11T00:00:00Z','2026-09-11T00:00:02Z',11,7,18,'EXACT')
                """, TASK, OWNER, AGENT);
        jdbc.update("""
                INSERT INTO agent_config_version(id,user_id,agent_id,schema_version,hash_algorithm_version,config_hash,config_json)
                VALUES (33010,?,?,'agent-config-v1','config-canonical-json-v1',repeat('b',64),'{}')
                """, OWNER, AGENT);
        jdbc.update("UPDATE agent_task SET config_version_id=33010,config_hash=repeat('b',64),effective_config_hash=repeat('c',64),hash_algorithm_version='config-canonical-json-v1' WHERE id=?", TASK);
        jdbc.update("""
                INSERT INTO agent_step(id,task_id,step_index,step_type,status,title,summary,started_at,ended_at,latency_ms,created_at)
                VALUES (33005,?,0,'LLM_FINAL_GENERATION','SUCCESS','Final','{"reasoning":"hidden fixture"}',
                '2026-09-11T00:00:01Z','2026-09-11T00:00:02Z',1000,'2026-09-11T00:00:01Z')
                """, TASK);
        jdbc.update("""
                INSERT INTO llm_call_log(id,task_id,step_id,call_type,provider,requested_model,request_snapshot,
                response_text,input_tokens,output_tokens,total_tokens,usage_quality,latency_ms,status,created_at)
                VALUES (33006,?,33005,'FINAL_GENERATION','controlled','historical-model',
                '{"apiKey":"fixture-secret","messages":[{"role":"user","content":"authorization: fixture-token"}]}',
                '{"answer":"safe","reasoning":"hidden fixture"}',11,7,18,'EXACT',1000,'SUCCESS','2026-09-11T00:00:02Z')
                """, TASK);
        jdbc.update("""
                INSERT INTO agent_task_event(id,task_id,sequence_no,event_type,payload,created_at)
                VALUES (33007,?,1,'TASK_CREATED','{}','2026-09-11T00:00:00Z'),
                (33008,?,2,'TASK_COMPLETED','{"authorization":"fixture-token"}','2026-09-11T00:00:02Z')
                """, TASK, TASK);
    }

    @Test
    void stableOwnerScopedSanitizedSourceMatchesTraceAndDoesNotExecuteOrWrite() throws Exception {
        List<String> before = databaseState();
        JsonNode first = ok();
        JsonNode second = ok();
        assertThat(first.path("sourceTraceHash").asText()).isEqualTo(second.path("sourceTraceHash").asText())
                .isEqualTo("sha256:" + ConfigCanonicalJson.sha256(first.path("source")));
        assertThat(first.path("source")).isEqualTo(payloads.project(get(OWNER, "/trace").getBody().path("data")));
        assertThat(first.at("/source/executionSnapshot/agent/systemPrompt").asText()).isEqualTo("Historical prompt");
        assertThat(first.toString()).doesNotContain("fixture-secret", "fixture-token", "hidden fixture", "Current prompt");
        assertThat(first.at("/completeness/status").asText()).isEqualTo("COMPLETE");
        assertThat(first.at("/completeness/executionLatencyMs").asLong()).isEqualTo(1000);
        assertThat(databaseState()).isEqualTo(before);
        verifyNoInteractions(llm, embeddings, vectors, tools);
    }

    @Test
    void unauthorizedMissingAndNonterminalHavePreciseHttpBoundaries() {
        assertThat(get(OTHER, "/episode").getStatusCode().value()).isEqualTo(404);
        assertThat(http.getForEntity("/api/v1/tasks/33004/episode", JsonNode.class).getStatusCode().value()).isEqualTo(401);
        jdbc.update("UPDATE agent_task SET status='RUNNING',phase='GENERATING',termination_reason=NULL,completed_at=NULL,final_answer=NULL WHERE id=?", TASK);
        ResponseEntity<JsonNode> response = get(OWNER, "/episode");
        assertThat(response.getStatusCode().value()).isEqualTo(409);
        assertThat(response.getBody().path("code").asText()).isEqualTo("TASK_NOT_TERMINAL");
        jdbc.update("UPDATE agent_task SET status='QUEUED',phase=NULL,started_at=NULL WHERE id=?", TASK);
        assertThat(get(OWNER, "/episode").getStatusCode().value()).isEqualTo(409);
        verifyNoInteractions(llm, embeddings, vectors, tools);
    }

    @Test
    void retainedPartialUsageAndRecoverySettlementNeverBecomeExactLatency() {
        jdbc.update("""
                UPDATE agent_task SET status='FAILED',termination_reason='SYSTEM_ERROR',final_answer=NULL,
                error_code='TASK_RESTART_INTERRUPTED',error_message='Interrupted',completed_at='2026-09-12T08:00:00Z',
                recovery_metadata='{"executionOutcome":"UNKNOWN","recordCompleteness":"UNCONFIRMED",
                "counterCompleteness":"UNCONFIRMED","recordedLlmCalls":1,"recordedToolCalls":0,
                "recordedUsage":{"inputTokens":11,"outputTokens":7,"totalTokens":18,"tokenUsageQuality":"EXACT"}}'
                WHERE id=?
                """, TASK);
        JsonNode result = ok();
        assertThat(result.at("/source/task/totalTokens").asInt()).isEqualTo(18);
        assertThat(result.at("/source/task/recovery/recordedUsage/totalTokens").asInt()).isEqualTo(18);
        assertThat(result.at("/completeness/status").asText()).isEqualTo("PARTIAL");
        assertThat(result.at("/completeness/executionOutcome").asText()).isEqualTo("UNKNOWN");
        assertThat(result.at("/completeness/executionLatencyMs").isNull()).isTrue();
        assertThat(result.at("/completeness/executionLatencyReason").asText())
                .isEqualTo("RECOVERY_SETTLEMENT_NOT_EXECUTION_DURATION");
    }

    @Test
    void retentionLossChangesHashAndReportsMissingInsteadOfRebuildingHistory() {
        String priorHash = ok().path("sourceTraceHash").asText();
        jdbc.update("DELETE FROM agent_task_event WHERE task_id=? AND sequence_no=1", TASK);
        jdbc.update("DELETE FROM llm_call_log WHERE task_id=?", TASK);
        jdbc.update("DELETE FROM agent_step WHERE task_id=?", TASK);
        JsonNode result = ok();
        assertThat(result.path("sourceTraceHash").asText()).isNotEqualTo(priorHash);
        assertThat(result.at("/completeness/status").asText()).isEqualTo("PARTIAL");
        assertThat(result.at("/completeness/eventSequenceComplete").asBoolean()).isFalse();
        assertThat(result.at("/completeness/missingSources").toString())
                .contains("EVENT_SEQUENCE_GAP", "TRACE_RECORDS_UNAVAILABLE", "FINAL_CALL_RECORDS_MISSING");
        assertThat(result.at("/source/steps").isEmpty()).isTrue();
    }

    @Test
    void cachedToolReuseStepIsCompleteWhileUnreusedMissingLogRemainsPartial() {
        jdbc.update("""
                INSERT INTO agent_step(id,task_id,step_index,step_type,status,title,summary,started_at,ended_at,latency_ms,created_at)
                VALUES (33011,?,1,'TOOL_CALL','SUCCESS','Reused','{"stepId":"33011","toolCode":"order_query","reused":true}',
                '2026-09-11T00:00:01Z','2026-09-11T00:00:02Z',1000,'2026-09-11T00:00:01Z')
                """, TASK);
        JsonNode reused = ok();
        assertThat(reused.at("/completeness/status").asText()).isEqualTo("COMPLETE");
        assertThat(reused.at("/completeness/missingSources").isEmpty()).isTrue();
        jdbc.update("UPDATE agent_step SET summary='{\"stepId\":\"33011\",\"toolCode\":\"order_query\",\"reused\":false}' WHERE id=33011");
        JsonNode unreused = ok();
        assertThat(unreused.at("/completeness/status").asText()).isEqualTo("PARTIAL");
        assertThat(unreused.at("/completeness/missingSources").toString()).contains("STEP_CALL_RECORDS_MISSING:33011");
    }

    @Test
    void countCapacityAllows10000AndRejects10001WithoutSilentTruncation() {
        jdbc.update("DELETE FROM agent_task_event WHERE task_id=?", TASK);
        jdbc.update("""
                INSERT INTO agent_task_event(id,task_id,sequence_no,event_type,payload,created_at)
                SELECT 100000+n,?,n,'TASK_STARTED','{}','2026-09-11T00:00:01Z' FROM generate_series(1,10000) n
                """, TASK);
        jdbc.update("UPDATE agent_task SET last_event_sequence=10000 WHERE id=?", TASK);
        assertThat(ok().at("/source/events").size()).isEqualTo(10000);
        jdbc.update("INSERT INTO agent_task_event VALUES (110001,?,10001,'TASK_COMPLETED','{}','2026-09-11T00:00:02Z')", TASK);
        jdbc.update("UPDATE agent_task SET last_event_sequence=10001 WHERE id=?", TASK);
        assertLimit();
    }

    @Test
    void utf8ByteLimitRejectsOversizedMultibyteBody() {
        jdbc.update("UPDATE agent_task SET final_answer=repeat('界',1500000) WHERE id=?", TASK);
        assertLimit();
        jdbc.update("UPDATE agent_task SET final_answer=repeat('a',1500000) WHERE id=?", TASK);
        assertThat(ok().at("/source/task/finalAnswer").asText()).hasSize(1500000);
    }

    @Test
    void missingHistoricalIdentityAndRawSensitiveTextStayExplicit() {
        jdbc.update("""
                UPDATE agent_task SET config_version_id=NULL,config_hash=NULL,effective_config_hash=NULL,hash_algorithm_version=NULL,
                execution_snapshot='{}',user_input='{"ZHIPU_API_KEY":"providerfixture2","text":"Bearer fixture.raw.token <think>private hidden text</think>"}',
                final_answer='sk-fixtureabcdefghijklmnop OPENAI_API_KEY=providerfixture' WHERE id=?
                """, TASK);
        JsonNode result = ok();
        assertThat(result.toString()).doesNotContain("fixture.raw.token", "private hidden text", "sk-fixtureabcdefghijklmnop", "providerfixture", "providerfixture2");
        assertThat(result.at("/completeness/missingSources").toString())
                .contains("CONFIGURATION_PROVENANCE_MISSING", "EXECUTION_SNAPSHOT_VERSION_MISSING");
        assertThat(result.at("/completeness/status").asText()).isEqualTo("PARTIAL");
    }

    @Test
    void taskAndTraceStayInOneReadOnlyRepeatableReadSnapshotDuringConcurrentCommit() {
        doAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isCurrentTransactionReadOnly()).isTrue();
            assertThat(jdbc.queryForObject("SHOW transaction_isolation", String.class)).isEqualTo("repeatable read");
            TransactionTemplate writer = new TransactionTemplate(transactionManager);
            writer.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            writer.executeWithoutResult(ignored -> {
                jdbc.update("UPDATE agent_task SET final_answer='newly committed answer',last_event_sequence=3 WHERE id=?", TASK);
                jdbc.update("INSERT INTO agent_task_event VALUES (33009,?,3,'TASK_COMPLETED','{}','2026-09-11T00:00:03Z')", TASK);
            });
            return invocation.callRealMethod();
        }).when(traces).projectPublicTrace(any());
        TaskEpisodeResponse result = episodes.findOwnedEpisode(OWNER, TASK);
        assertThat(result.source().at("/task/finalAnswer").asText()).isEqualTo("Historical answer");
        assertThat(result.source().path("events").size()).isEqualTo(2);
        assertThat(result.completeness().path("counts").path("events").asInt()).isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT last_event_sequence FROM agent_task WHERE id=?", Long.class, TASK)).isEqualTo(3);
    }

    private void assertLimit() {
        ResponseEntity<JsonNode> response = get(OWNER, "/episode");
        assertThat(response.getStatusCode().value()).isEqualTo(422);
        assertThat(response.getBody().path("code").asText()).isEqualTo("EPISODE_EXPORT_LIMIT_EXCEEDED");
    }
    private JsonNode ok() {
        ResponseEntity<JsonNode> response = get(OWNER, "/episode");
        assertThat(response.getStatusCode().value()).as(response.getBody().toString()).isEqualTo(200);
        return response.getBody().path("data");
    }
    private ResponseEntity<JsonNode> get(long userId, String suffix) {
        AppUser user = new AppUser(); user.setId(userId);
        HttpHeaders headers = new HttpHeaders(); headers.setBearerAuth(jwt.issueAccessToken(user).value());
        return http.exchange("/api/v1/tasks/" + TASK + suffix, HttpMethod.GET, new HttpEntity<>(headers), JsonNode.class);
    }
    private List<String> databaseState() {
        return List.of("agent_task", "agent_task_event", "agent_step", "llm_call_log", "tool_call_log").stream()
                .map(table -> jdbc.queryForObject("SELECT coalesce(jsonb_agg(to_jsonb(t) ORDER BY id),'[]')::text FROM "
                        + table + " t", String.class)).toList();
    }
}
