package com.agentflow.agent.trace;

import java.util.Map;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** Counts before materializing records, within the same owner-checked read snapshot. */
@Mapper
public interface EpisodeInventoryMapper {
    @Select("SELECT status FROM agent_task WHERE id=#{taskId} AND user_id=#{ownerId}")
    @Options(useCache = false)
    String ownedStatus(@Param("taskId") long taskId, @Param("ownerId") long ownerId);

    @Select("""
            SELECT
              (SELECT count(*) FROM agent_step WHERE task_id=#{taskId}) AS steps,
              (SELECT count(*) FROM llm_call_log WHERE task_id=#{taskId}) AS "llmCalls",
              (SELECT count(*) FROM rag_retrieval_log WHERE task_id=#{taskId}) AS "ragRetrievals",
              (SELECT count(*) FROM rag_retrieval_hit h JOIN rag_retrieval_log r ON r.id=h.retrieval_id
                WHERE r.task_id=#{taskId}) AS "ragHits",
              (SELECT count(*) FROM tool_call_log WHERE task_id=#{taskId}) AS "toolCalls",
              (SELECT count(*) FROM policy_check_log WHERE task_id=#{taskId}) AS "policyChecks",
              (SELECT count(*) FROM approval_request WHERE task_id=#{taskId}) AS approvals,
              (SELECT count(*) FROM agent_task_event WHERE task_id=#{taskId}) AS events
            """)
    @Options(useCache = false)
    Map<String, Long> counts(@Param("taskId") long taskId);

    /** Conservative source budget prevents loading large historical payloads into the JVM. */
    @Select("""
            SELECT coalesce(sum(bytes),0)::bigint FROM (
              SELECT octet_length(row_to_json(t)::text)::bigint AS bytes FROM agent_task t WHERE id=#{taskId}
              UNION ALL SELECT octet_length(row_to_json(t)::text) FROM agent_step t WHERE task_id=#{taskId}
              UNION ALL SELECT octet_length(row_to_json(t)::text) FROM llm_call_log t WHERE task_id=#{taskId}
              UNION ALL SELECT octet_length(row_to_json(t)::text) FROM rag_retrieval_log t WHERE task_id=#{taskId}
              UNION ALL SELECT octet_length(row_to_json(t)::text) FROM rag_retrieval_hit t
                JOIN rag_retrieval_log r ON r.id=t.retrieval_id WHERE r.task_id=#{taskId}
              UNION ALL SELECT octet_length(row_to_json(t)::text) FROM tool_call_log t WHERE task_id=#{taskId}
              UNION ALL SELECT octet_length(row_to_json(t)::text) FROM policy_check_log t WHERE task_id=#{taskId}
              UNION ALL SELECT octet_length(row_to_json(t)::text) FROM approval_request t WHERE task_id=#{taskId}
              UNION ALL SELECT octet_length(row_to_json(t)::text) FROM agent_task_event t WHERE task_id=#{taskId}
            ) source_size
            """)
    @Options(useCache = false)
    long sourceBytes(@Param("taskId") long taskId);
}
