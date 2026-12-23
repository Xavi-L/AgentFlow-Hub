package com.agentflow.agent.approval.repository;

import com.agentflow.agent.approval.model.ApprovalRequestRecord;
import java.time.OffsetDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** PostgreSQL persistence and conditional transitions for {@code approval_request}. */
@Mapper
public interface ApprovalRequestMapper {

    @Insert("""
            INSERT INTO approval_request (
                id, task_id, step_id, user_id, tool_id, tool_code, tool_name,
                side_effect_class, input_schema_hash, arguments_snapshot, arguments_hash,
                policy_check_log_id, status, decision_by, decision_comment, decided_at,
                expires_at, resume_checkpoint, resume_consumed_at, created_at, updated_at
            ) VALUES (
                #{id}, #{taskId}, #{stepId}, #{userId}, #{toolId}, #{toolCode}, #{toolName},
                #{sideEffectClass}, #{inputSchemaHash},
                CAST(#{argumentsSnapshotJson,jdbcType=VARCHAR} AS JSONB), #{argumentsHash},
                #{policyCheckLogId}, #{status}, #{decisionBy}, #{decisionComment}, #{decidedAt},
                #{expiresAt}, CAST(#{resumeCheckpointJson,jdbcType=VARCHAR} AS JSONB),
                #{resumeConsumedAt}, #{createdAt}, #{updatedAt}
            )
            """)
    int insertRequest(ApprovalRequestRecord record);

    @Results(id = "approvalRequestResult", value = {
            @Result(id = true, property = "id", column = "id"),
            @Result(property = "taskId", column = "task_id"),
            @Result(property = "stepId", column = "step_id"),
            @Result(property = "userId", column = "user_id"),
            @Result(property = "toolId", column = "tool_id"),
            @Result(property = "toolCode", column = "tool_code"),
            @Result(property = "toolName", column = "tool_name"),
            @Result(property = "sideEffectClass", column = "side_effect_class"),
            @Result(property = "inputSchemaHash", column = "input_schema_hash"),
            @Result(property = "argumentsSnapshotJson", column = "arguments_snapshot_json"),
            @Result(property = "argumentsHash", column = "arguments_hash"),
            @Result(property = "policyCheckLogId", column = "policy_check_log_id"),
            @Result(property = "status", column = "status"),
            @Result(property = "decisionBy", column = "decision_by"),
            @Result(property = "decisionComment", column = "decision_comment"),
            @Result(property = "decidedAt", column = "decided_at"),
            @Result(property = "expiresAt", column = "expires_at"),
            @Result(property = "resumeCheckpointJson", column = "resume_checkpoint_json"),
            @Result(property = "resumeConsumedAt", column = "resume_consumed_at"),
            @Result(property = "createdAt", column = "created_at"),
            @Result(property = "updatedAt", column = "updated_at")
    })
    @Select("""
            SELECT id, task_id, step_id, user_id, tool_id, tool_code, tool_name,
                   side_effect_class, input_schema_hash,
                   arguments_snapshot::text AS arguments_snapshot_json, arguments_hash,
                   policy_check_log_id, status, decision_by, decision_comment, decided_at,
                   expires_at, resume_checkpoint::text AS resume_checkpoint_json,
                   resume_consumed_at, created_at, updated_at
            FROM approval_request
            WHERE id = #{approvalId}
            """)
    @Options(useCache = false)
    ApprovalRequestRecord selectById(@Param("approvalId") long approvalId);

    @ResultMap("approvalRequestResult")
    @Select("""
            SELECT id, task_id, step_id, user_id, tool_id, tool_code, tool_name,
                   side_effect_class, input_schema_hash,
                   arguments_snapshot::text AS arguments_snapshot_json, arguments_hash,
                   policy_check_log_id, status, decision_by, decision_comment, decided_at,
                   expires_at, resume_checkpoint::text AS resume_checkpoint_json,
                   resume_consumed_at, created_at, updated_at
            FROM approval_request
            WHERE id = #{approvalId}
            FOR UPDATE
            """)
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE, timeout = 5)
    ApprovalRequestRecord selectByIdForUpdate(@Param("approvalId") long approvalId);

    @ResultMap("approvalRequestResult")
    @Select("""
            SELECT id, task_id, step_id, user_id, tool_id, tool_code, tool_name,
                   side_effect_class, input_schema_hash,
                   arguments_snapshot::text AS arguments_snapshot_json, arguments_hash,
                   policy_check_log_id, status, decision_by, decision_comment, decided_at,
                   expires_at, resume_checkpoint::text AS resume_checkpoint_json,
                   resume_consumed_at, created_at, updated_at
            FROM approval_request
            WHERE task_id = #{taskId}
              AND status = 'PENDING'
            LIMIT 1
            """)
    @Options(useCache = false)
    ApprovalRequestRecord selectPendingByTaskId(@Param("taskId") long taskId);

    @ResultMap("approvalRequestResult")
    @Select("""
            SELECT id, task_id, step_id, user_id, tool_id, tool_code, tool_name,
                   side_effect_class, input_schema_hash,
                   arguments_snapshot::text AS arguments_snapshot_json, arguments_hash,
                   policy_check_log_id, status, decision_by, decision_comment, decided_at,
                   expires_at, resume_checkpoint::text AS resume_checkpoint_json,
                   resume_consumed_at, created_at, updated_at
            FROM approval_request
            WHERE task_id = #{taskId}
            ORDER BY created_at ASC, id ASC
            """)
    @Options(useCache = false)
    List<ApprovalRequestRecord> selectByTaskIdOrdered(@Param("taskId") long taskId);

    @ResultMap("approvalRequestResult")
    @Select("""
            <script>
            SELECT id, task_id, step_id, user_id, tool_id, tool_code, tool_name,
                   side_effect_class, input_schema_hash,
                   arguments_snapshot::text AS arguments_snapshot_json, arguments_hash,
                   policy_check_log_id, status, decision_by, decision_comment, decided_at,
                   expires_at, resume_checkpoint::text AS resume_checkpoint_json,
                   resume_consumed_at, created_at, updated_at
            FROM approval_request
            <where>
              <if test="userId != null">
                AND user_id = #{userId}
              </if>
              <if test="status != null">
                AND status = #{status}
              </if>
            </where>
            ORDER BY CASE WHEN status = 'PENDING' THEN 0 ELSE 1 END, created_at DESC, id DESC
            LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    @Options(useCache = false)
    List<ApprovalRequestRecord> selectPage(
            @Param("userId") Long userId,
            @Param("status") String status,
            @Param("limit") int limit,
            @Param("offset") long offset
    );

    @Select("""
            <script>
            SELECT COUNT(*)
            FROM approval_request
            <where>
              <if test="userId != null">
                AND user_id = #{userId}
              </if>
              <if test="status != null">
                AND status = #{status}
              </if>
            </where>
            </script>
            """)
    @Options(useCache = false)
    long countPage(
            @Param("userId") Long userId,
            @Param("status") String status
    );

    @ResultMap("approvalRequestResult")
    @Select("""
            SELECT id, task_id, step_id, user_id, tool_id, tool_code, tool_name,
                   side_effect_class, input_schema_hash,
                   arguments_snapshot::text AS arguments_snapshot_json, arguments_hash,
                   policy_check_log_id, status, decision_by, decision_comment, decided_at,
                   expires_at, resume_checkpoint::text AS resume_checkpoint_json,
                   resume_consumed_at, created_at, updated_at
            FROM approval_request
            WHERE status = 'PENDING'
              AND expires_at <= #{now}
            ORDER BY expires_at ASC, id ASC
            LIMIT #{limit}
            """)
    @Options(useCache = false)
    List<ApprovalRequestRecord> selectExpiredPending(
            @Param("now") OffsetDateTime now,
            @Param("limit") int limit
    );

    @Update("""
            UPDATE approval_request
            SET status = #{decision},
                decision_by = #{decisionBy},
                decision_comment = #{comment},
                decided_at = #{decidedAt},
                updated_at = #{decidedAt}
            WHERE id = #{approvalId}
              AND status = 'PENDING'
              AND expires_at > #{decidedAt}
            """)
    int decidePending(
            @Param("approvalId") long approvalId,
            @Param("decision") String decision,
            @Param("decisionBy") long decisionBy,
            @Param("comment") String comment,
            @Param("decidedAt") OffsetDateTime decidedAt
    );

    @Update("""
            UPDATE approval_request
            SET status = 'EXPIRED',
                decided_at = #{expiredAt},
                updated_at = #{expiredAt}
            WHERE id = #{approvalId}
              AND status = 'PENDING'
              AND expires_at <= #{expiredAt}
            """)
    int expirePending(
            @Param("approvalId") long approvalId,
            @Param("expiredAt") OffsetDateTime expiredAt
    );

    @Update("""
            UPDATE approval_request
            SET status = 'CANCELLED',
                decision_by = #{cancelledBy},
                decided_at = #{cancelledAt},
                updated_at = #{cancelledAt}
            WHERE id = #{approvalId}
              AND status = 'PENDING'
            """)
    int cancelPending(
            @Param("approvalId") long approvalId,
            @Param("cancelledBy") long cancelledBy,
            @Param("cancelledAt") OffsetDateTime cancelledAt
    );

    /** Atomically claims the unconsumed APPROVED/REJECTED approval driving this task's resume. */
    @ResultMap("approvalRequestResult")
    @Select("""
            UPDATE approval_request
            SET resume_consumed_at = #{consumedAt},
                updated_at = GREATEST(updated_at, #{consumedAt})
            WHERE id = (
                SELECT id
                FROM approval_request
                WHERE task_id = #{taskId}
                  AND status IN ('APPROVED', 'REJECTED')
                  AND resume_consumed_at IS NULL
                ORDER BY decided_at DESC, id DESC
                LIMIT 1
                FOR UPDATE
            )
              AND resume_consumed_at IS NULL
            RETURNING id, task_id, step_id, user_id, tool_id, tool_code, tool_name,
                      side_effect_class, input_schema_hash,
                      arguments_snapshot::text AS arguments_snapshot_json, arguments_hash,
                      policy_check_log_id, status, decision_by, decision_comment, decided_at,
                      expires_at, resume_checkpoint::text AS resume_checkpoint_json,
                      resume_consumed_at, created_at, updated_at
            """)
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    ApprovalRequestRecord claimPendingResumeForTask(
            @Param("taskId") long taskId,
            @Param("consumedAt") OffsetDateTime consumedAt
    );
}
