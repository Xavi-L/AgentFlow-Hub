package com.agentflow.agent.binding.repository;

import com.agentflow.agent.binding.model.AgentToolBinding;
import com.agentflow.agent.binding.model.BoundToolDefinitionRow;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import java.util.List;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;

/** Owner-scoped persistence and safe snapshot reads for Agent tool bindings. */
@Mapper
public interface AgentToolBindingMapper extends BaseMapper<AgentToolBinding> {

    @Select("SELECT * FROM agent_tool_binding WHERE agent_id=#{agentId} AND user_id=#{userId} ORDER BY tool_id")
    List<AgentToolBinding> selectConfigurationBindings(@Param("agentId") long agentId, @Param("userId") long userId);

    @Results({
            @Result(property = "toolId", column = "tool_id"),
            @Result(property = "toolCode", column = "tool_code"),
            @Result(property = "inputSchemaJson", column = "input_schema_json"),
            @Result(property = "configJson", column = "config_json"),
            @Result(property = "timeoutMs", column = "timeout_ms"),
            @Result(property = "type", column = "type"),
            @Result(property = "mcpServerId", column = "mcp_server_id"),
            @Result(property = "mcpServerCode", column = "mcp_server_code"),
            @Result(property = "mcpServerTimeoutMs", column = "mcp_server_timeout_ms"),
            @Result(property = "retryCount", column = "retry_count"),
            @Result(property = "requiresConfirmation", column = "requires_confirmation"),
            @Result(property = "permissionLevel", column = "permission_level"),
            @Result(property = "sideEffectClass", column = "side_effect_class")
    })
    @Select("""
            <script>
            SELECT td.id AS tool_id,
                   td.tool_code,
                   td.name,
                   td.description,
                   td.input_schema::text AS input_schema_json,
                   td.config::text AS config_json,
                   td.timeout_ms,
                   td.type,
                   td.mcp_server_id,
                   ms.server_code AS mcp_server_code,
                   ms.timeout_ms AS mcp_server_timeout_ms,
                   td.retry_count,
                   td.requires_confirmation,
                   td.permission_level,
                   td.side_effect_class
            FROM tool_definition td
            LEFT JOIN mcp_server ms ON ms.id = td.mcp_server_id AND ms.deleted_at IS NULL
            WHERE td.id IN
            <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
              AND td.status = 'ACTIVE'
              AND td.deleted_at IS NULL
              AND (
                (td.type = 'BUILTIN' AND td.tool_code IN ('order_query', 'payment_log_query', 'payment_issue_ticket_create'))
                OR (
                  td.type = 'MCP'
                  AND td.retry_count = 0
                  AND td.requires_confirmation = FALSE
                  AND COALESCE((td.config ->> 'readonly')::boolean, false) = TRUE
                  AND COALESCE((td.config ->> 'schemaDrifted')::boolean, false) = FALSE
                  AND COALESCE((td.config ->> 'remoteMissing')::boolean, false) = FALSE
                  AND ms.id IS NOT NULL
                  AND ms.status = 'ACTIVE'
                  AND ms.transport_type = 'STREAMABLE_HTTP'
                )
              )
            ORDER BY td.id
            </script>
            """)
    List<BoundToolDefinitionRow> selectSelectedSnapshotTools(@Param("ids") List<Long> ids);

    @Select("""
            SELECT tool_id
            FROM agent_tool_binding
            WHERE agent_id = #{agentId}
              AND user_id = #{userId}
              AND enabled = TRUE
            ORDER BY priority ASC, tool_id ASC
            """)
    List<Long> selectBoundToolIds(
            @Param("agentId") Long agentId,
            @Param("userId") Long userId
    );

    @Select("""
            <script>
            SELECT td.id
            FROM tool_definition td
            LEFT JOIN mcp_server ms ON ms.id = td.mcp_server_id AND ms.deleted_at IS NULL
            WHERE td.id IN
              <foreach collection="toolIds" item="toolId" open="(" separator="," close=")">
                #{toolId}
              </foreach>
              AND td.status = 'ACTIVE'
              AND td.deleted_at IS NULL
              AND (
                (td.type = 'BUILTIN' AND td.tool_code IN ('order_query', 'payment_log_query', 'payment_issue_ticket_create'))
                OR (
                  td.type = 'MCP'
                  AND td.retry_count = 0
                  AND td.requires_confirmation = FALSE
                  AND COALESCE((td.config ->> 'readonly')::boolean, false) = TRUE
                  AND COALESCE((td.config ->> 'schemaDrifted')::boolean, false) = FALSE
                  AND COALESCE((td.config ->> 'remoteMissing')::boolean, false) = FALSE
                  AND ms.id IS NOT NULL
                  AND ms.status = 'ACTIVE'
                  AND ms.transport_type = 'STREAMABLE_HTTP'
                )
              )
            ORDER BY td.id ASC
            </script>
            """)
    List<Long> selectBindableToolIds(@Param("toolIds") List<Long> toolIds);

    @Delete("""
            DELETE FROM agent_tool_binding
            WHERE agent_id = #{agentId}
              AND user_id = #{userId}
            """)
    int deleteOwnedByAgent(
            @Param("agentId") Long agentId,
            @Param("userId") Long userId
    );

    @Results({
            @Result(property = "toolId", column = "tool_id"),
            @Result(property = "toolCode", column = "tool_code"),
            @Result(property = "inputSchemaJson", column = "input_schema_json"),
            @Result(property = "configJson", column = "config_json"),
            @Result(property = "timeoutMs", column = "timeout_ms"),
            @Result(property = "type", column = "type"),
            @Result(property = "mcpServerId", column = "mcp_server_id"),
            @Result(property = "mcpServerCode", column = "mcp_server_code"),
            @Result(property = "mcpServerTimeoutMs", column = "mcp_server_timeout_ms"),
            @Result(property = "retryCount", column = "retry_count"),
            @Result(property = "requiresConfirmation", column = "requires_confirmation"),
            @Result(property = "permissionLevel", column = "permission_level"),
            @Result(property = "sideEffectClass", column = "side_effect_class")
    })
    @Select("""
            SELECT td.id AS tool_id,
                   td.tool_code,
                   td.name,
                   td.description,
                   td.input_schema::text AS input_schema_json,
                   td.config::text AS config_json,
                   td.timeout_ms,
                   td.type,
                   td.mcp_server_id,
                   ms.server_code AS mcp_server_code,
                   ms.timeout_ms AS mcp_server_timeout_ms,
                   td.retry_count,
                   td.requires_confirmation,
                   td.permission_level,
                   td.side_effect_class
            FROM agent_tool_binding atb
            JOIN tool_definition td
              ON td.id = atb.tool_id
             AND td.status = 'ACTIVE'
             AND td.deleted_at IS NULL
            LEFT JOIN mcp_server ms ON ms.id = td.mcp_server_id AND ms.deleted_at IS NULL
            WHERE atb.agent_id = #{agentId}
              AND atb.user_id = #{userId}
              AND atb.enabled = TRUE
              AND (
                (td.type = 'BUILTIN' AND td.tool_code IN ('order_query', 'payment_log_query', 'payment_issue_ticket_create'))
                OR (
                  td.type = 'MCP'
                  AND td.retry_count = 0
                  AND td.requires_confirmation = FALSE
                  AND COALESCE((td.config ->> 'readonly')::boolean, false) = TRUE
                  AND COALESCE((td.config ->> 'schemaDrifted')::boolean, false) = FALSE
                  AND COALESCE((td.config ->> 'remoteMissing')::boolean, false) = FALSE
                  AND ms.id IS NOT NULL
                  AND ms.status = 'ACTIVE'
                  AND ms.transport_type = 'STREAMABLE_HTTP'
                )
              )
            ORDER BY atb.priority ASC, td.id ASC
            """)
    List<BoundToolDefinitionRow> selectSnapshotTools(
            @Param("agentId") Long agentId,
            @Param("userId") Long userId
    );
}
