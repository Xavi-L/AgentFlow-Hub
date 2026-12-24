package com.agentflow.agent.repository;

import com.agentflow.agent.model.AgentApp;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import java.time.OffsetDateTime;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** Agent root-resource persistence with explicit current-owner visibility scopes. */
@Mapper
public interface AgentAppMapper extends BaseMapper<AgentApp> {

    /**
     * Selects the complete public configuration only inside the requested ID, owner, and
     * non-deleted scope. Internal owner/config/deletion fields are not projected.
     */
    @Select("""
            SELECT id,
                   name,
                   description,
                   system_prompt,
                   model_provider,
                   model_name,
                   temperature,
                   top_p,
                   max_steps,
                   max_tool_calls,
                   max_tokens,
                   timeout_seconds,
                   decision_max_output_tokens,
                   final_max_output_tokens,
                   decision_response_format,
                   thinking_mode,
                   model_call_timeout_seconds,
                   decision_protocol_mode,
                   retrieval_mode,
                   final_streaming_enabled,
                   decision_repair_enabled,
                   status,
                   created_at,
                   updated_at
            FROM agent_app
            WHERE id = #{agentId}
              AND user_id = #{userId}
              AND deleted_at IS NULL
            """)
    AgentApp selectVisibleOwnedById(
            @Param("agentId") Long agentId,
            @Param("userId") Long userId
    );

    /**
     * Locks one complete public configuration inside the same ID, owner, and live scope used
     * by the write. The lock is held by the surrounding V32 or V34 transaction.
     */
    @Select("""
            SELECT id,
                   name,
                   description,
                   system_prompt,
                   model_provider,
                   model_name,
                   temperature,
                   top_p,
                   max_steps,
                   max_tool_calls,
                   max_tokens,
                   timeout_seconds,
                   decision_max_output_tokens,
                   final_max_output_tokens,
                   decision_response_format,
                   thinking_mode,
                   model_call_timeout_seconds,
                   decision_protocol_mode,
                   retrieval_mode,
                   final_streaming_enabled,
                   decision_repair_enabled,
                   status,
                   created_at,
                   updated_at
            FROM agent_app
            WHERE id = #{agentId}
              AND user_id = #{userId}
              AND deleted_at IS NULL
            FOR UPDATE
            """)
    AgentApp selectVisibleOwnedByIdForUpdate(
            @Param("agentId") Long agentId,
            @Param("userId") Long userId
    );

    /**
     * Snapshot creation changes no Agent key. Keep configuration/binding writers excluded while
     * allowing task foreign-key KEY SHARE checks, so a duplicate INSERT cannot deadlock a Runner.
     */
    @Select("""
            SELECT id, name, description, system_prompt, model_provider, model_name,
                   temperature, top_p, max_steps, max_tool_calls, max_tokens,
                   timeout_seconds, decision_max_output_tokens, final_max_output_tokens, decision_response_format, thinking_mode, model_call_timeout_seconds, decision_protocol_mode, retrieval_mode, final_streaming_enabled, decision_repair_enabled,
                   status, created_at, updated_at
            FROM agent_app
            WHERE id = #{agentId}
              AND user_id = #{userId}
              AND deleted_at IS NULL
            FOR NO KEY UPDATE
            """)
    AgentApp selectVisibleOwnedByIdForSnapshot(
            @Param("agentId") Long agentId,
            @Param("userId") Long userId
    );

    /** Writes only V32's public configuration allowlist and the server-owned update timestamp. */
    @Update("""
            UPDATE agent_app
            SET name = #{agent.name},
                description = #{agent.description},
                system_prompt = #{agent.systemPrompt},
                model_provider = #{agent.modelProvider},
                model_name = #{agent.modelName},
                temperature = #{agent.temperature},
                top_p = #{agent.topP},
                max_steps = #{agent.maxSteps},
                max_tool_calls = #{agent.maxToolCalls},
                max_tokens = #{agent.maxTokens},
                timeout_seconds = #{agent.timeoutSeconds},
                decision_max_output_tokens = #{agent.decisionMaxOutputTokens,jdbcType=INTEGER},
                final_max_output_tokens = #{agent.finalMaxOutputTokens,jdbcType=INTEGER},
                decision_response_format = #{agent.decisionResponseFormat,jdbcType=VARCHAR},
                thinking_mode = #{agent.thinkingMode,jdbcType=VARCHAR},
                model_call_timeout_seconds = #{agent.modelCallTimeoutSeconds,jdbcType=INTEGER},
                decision_protocol_mode = #{agent.decisionProtocolMode,jdbcType=VARCHAR},
                retrieval_mode = #{agent.retrievalMode,jdbcType=VARCHAR},
                final_streaming_enabled = #{agent.finalStreamingEnabled,jdbcType=BOOLEAN},
                decision_repair_enabled = #{agent.decisionRepairEnabled,jdbcType=BOOLEAN},
                updated_at = #{agent.updatedAt}
            WHERE id = #{agentId}
              AND user_id = #{userId}
              AND deleted_at IS NULL
            """)
    int updateConfigOwned(
            @Param("agentId") Long agentId,
            @Param("userId") Long userId,
            @Param("agent") AgentApp agent
    );

    /**
     * Applies one locked V34 state transition without touching public configuration, owner,
     * internal config, creation time, or deletion state. The expected status is a defensive
     * consistency fence; after the row lock is acquired, a real transition must affect one row.
     */
    @Update("""
            UPDATE agent_app
            SET status = #{targetStatus},
                updated_at = #{updatedAt}
            WHERE id = #{agentId}
              AND user_id = #{userId}
              AND deleted_at IS NULL
              AND status = #{expectedStatus}
            """)
    int updateStatusOwned(
            @Param("agentId") Long agentId,
            @Param("userId") Long userId,
            @Param("expectedStatus") String expectedStatus,
            @Param("targetStatus") String targetStatus,
            @Param("updatedAt") OffsetDateTime updatedAt
    );

    /**
     * Marks only one current-owner, live Agent as deleted. Reusing the same timestamp parameter
     * makes deleted_at and updated_at identical; omitting a status predicate keeps both ACTIVE
     * and DISABLED rows eligible.
     */
    @Update("""
            UPDATE agent_app
            SET deleted_at = #{deletedAt},
                updated_at = #{deletedAt}
            WHERE id = #{agentId}
              AND user_id = #{userId}
              AND deleted_at IS NULL
            """)
    int softDeleteOwned(
            @Param("agentId") Long agentId,
            @Param("userId") Long userId,
            @Param("deletedAt") OffsetDateTime deletedAt
    );

    /**
     * The owner and live-row predicates are part of the SQL itself. The projection deliberately
     * excludes system_prompt, config, deleted_at, and execution budgets from list reads.
     */
    @Select("""
            SELECT id,
                   name,
                   description,
                   model_provider,
                   model_name,
                   status,
                   created_at,
                   updated_at
            FROM agent_app
            WHERE user_id = #{userId}
              AND deleted_at IS NULL
            ORDER BY created_at DESC, id DESC
            """)
    IPage<AgentApp> selectVisibleOwnedPage(
            Page<AgentApp> page,
            @Param("userId") Long userId
    );
}
