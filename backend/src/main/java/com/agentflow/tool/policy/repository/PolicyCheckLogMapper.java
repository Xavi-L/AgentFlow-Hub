package com.agentflow.tool.policy.repository;

import com.agentflow.tool.policy.model.PolicyCheckLogRecord;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;

/** PostgreSQL persistence for durable {@code policy_check_log} records. */
@Mapper
public interface PolicyCheckLogMapper {

    @Insert("""
            INSERT INTO policy_check_log (
                id, task_id, step_id, tool_id, tool_code,
                policy_version, decision, policy_codes, safe_reason,
                input_fingerprint, created_at
            ) VALUES (
                #{id}, #{taskId}, #{stepId}, #{toolId}, #{toolCode},
                #{policyVersion}, #{decision}, CAST(#{policyCodesJson,jdbcType=VARCHAR} AS JSONB),
                #{safeReason}, #{inputFingerprint}, #{createdAt}
            )
            """)
    int insertLog(PolicyCheckLogRecord record);

    @Results(id = "policyCheckLogResult", value = {
            @Result(id = true, property = "id", column = "id"),
            @Result(property = "taskId", column = "task_id"),
            @Result(property = "stepId", column = "step_id"),
            @Result(property = "toolId", column = "tool_id"),
            @Result(property = "toolCode", column = "tool_code"),
            @Result(property = "policyVersion", column = "policy_version"),
            @Result(property = "decision", column = "decision"),
            @Result(property = "policyCodesJson", column = "policy_codes_json"),
            @Result(property = "safeReason", column = "safe_reason"),
            @Result(property = "inputFingerprint", column = "input_fingerprint"),
            @Result(property = "createdAt", column = "created_at")
    })
    @Select("""
            SELECT id, task_id, step_id, tool_id, tool_code,
                   policy_version, decision, policy_codes::text AS policy_codes_json,
                   safe_reason, input_fingerprint, created_at
            FROM policy_check_log
            WHERE task_id = #{taskId}
            ORDER BY created_at ASC, id ASC
            """)
    @Options(useCache = false)
    List<PolicyCheckLogRecord> selectByTaskIdOrdered(@Param("taskId") long taskId);
}
