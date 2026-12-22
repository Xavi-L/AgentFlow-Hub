package com.agentflow.tool.repository;

import com.agentflow.tool.model.ToolDefinitionRow;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;

/** Database reads for global ACTIVE, non-deleted tool definitions. */
@Mapper
public interface ToolDefinitionMapper {

    @Results(id = "toolDefinitionResult", value = {
            @Result(id = true, property = "id", column = "id"),
            @Result(property = "toolCode", column = "tool_code"),
            @Result(property = "inputSchemaJson", column = "input_schema_json"),
            @Result(property = "outputSchemaJson", column = "output_schema_json"),
            @Result(property = "configJson", column = "config_json"),
            @Result(property = "timeoutMs", column = "timeout_ms"),
            @Result(property = "retryCount", column = "retry_count"),
            @Result(property = "requiresConfirmation", column = "requires_confirmation"),
            @Result(property = "permissionLevel", column = "permission_level"),
            @Result(property = "sideEffectClass", column = "side_effect_class"),
            @Result(property = "mcpServerId", column = "mcp_server_id"),
            @Result(property = "mcpServerCode", column = "mcp_server_code"),
            @Result(property = "mcpServerName", column = "mcp_server_name")
    })
    @Select("""
            SELECT td.id,
                   td.tool_code,
                   td.name,
                   td.description,
                   td.type,
                   td.input_schema::text AS input_schema_json,
                   td.output_schema::text AS output_schema_json,
                   td.config::text AS config_json,
                   td.timeout_ms,
                   td.retry_count,
                   td.requires_confirmation,
                   td.permission_level,
                   td.side_effect_class,
                   td.status,
                   td.mcp_server_id,
                   ms.server_code AS mcp_server_code,
                   ms.name AS mcp_server_name
            FROM tool_definition td
            LEFT JOIN mcp_server ms ON ms.id = td.mcp_server_id AND ms.deleted_at IS NULL
            WHERE td.id = #{toolId}
              AND td.status = 'ACTIVE'
              AND td.deleted_at IS NULL
            """)
    ToolDefinitionRow selectActiveById(@Param("toolId") Long toolId);

    @ResultMap("toolDefinitionResult")
    @Select("""
            SELECT td.id,
                   td.tool_code,
                   td.name,
                   td.description,
                   td.type,
                   td.input_schema::text AS input_schema_json,
                   td.output_schema::text AS output_schema_json,
                   td.config::text AS config_json,
                   td.timeout_ms,
                   td.retry_count,
                   td.requires_confirmation,
                   td.permission_level,
                   td.side_effect_class,
                   td.status,
                   td.mcp_server_id,
                   ms.server_code AS mcp_server_code,
                   ms.name AS mcp_server_name
            FROM tool_definition td
            LEFT JOIN mcp_server ms ON ms.id = td.mcp_server_id AND ms.deleted_at IS NULL
            WHERE td.status = 'ACTIVE'
              AND td.deleted_at IS NULL
              AND (
                td.type = 'BUILTIN'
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
            ORDER BY td.created_at ASC, td.id ASC
            """)
    List<ToolDefinitionRow> selectAllActive();
}
