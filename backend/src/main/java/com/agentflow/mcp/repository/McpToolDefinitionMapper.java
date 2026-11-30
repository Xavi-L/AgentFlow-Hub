package com.agentflow.mcp.repository;

import com.agentflow.mcp.model.McpToolDefinitionRow;
import java.time.OffsetDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** Persistence boundary for MCP-linked rows in {@code tool_definition}. */
@Mapper
public interface McpToolDefinitionMapper {

    @Results(id = "mcpToolDefinitionResult", value = {
            @Result(id = true, property = "id", column = "id"),
            @Result(property = "mcpServerId", column = "mcp_server_id"),
            @Result(property = "toolCode", column = "tool_code"),
            @Result(property = "name", column = "name"),
            @Result(property = "description", column = "description"),
            @Result(property = "type", column = "type"),
            @Result(property = "inputSchemaJson", column = "input_schema_json"),
            @Result(property = "outputSchemaJson", column = "output_schema_json"),
            @Result(property = "configJson", column = "config_json"),
            @Result(property = "timeoutMs", column = "timeout_ms"),
            @Result(property = "retryCount", column = "retry_count"),
            @Result(property = "requiresConfirmation", column = "requires_confirmation"),
            @Result(property = "permissionLevel", column = "permission_level"),
            @Result(property = "status", column = "status"),
            @Result(property = "createdAt", column = "created_at"),
            @Result(property = "updatedAt", column = "updated_at"),
            @Result(property = "deletedAt", column = "deleted_at")
    })
    @Select("""
            SELECT id,
                   mcp_server_id,
                   tool_code,
                   name,
                   description,
                   type,
                   input_schema::text AS input_schema_json,
                   output_schema::text AS output_schema_json,
                   config::text AS config_json,
                   timeout_ms,
                   retry_count,
                   requires_confirmation,
                   permission_level,
                   status,
                   created_at,
                   updated_at,
                   deleted_at
            FROM tool_definition
            WHERE mcp_server_id = #{serverId}
              AND type = 'MCP'
              AND deleted_at IS NULL
            ORDER BY created_at ASC, id ASC
            """)
    List<McpToolDefinitionRow> selectVisibleByServerId(@Param("serverId") Long serverId);

    @ResultMap("mcpToolDefinitionResult")
    @Select("""
            SELECT id,
                   mcp_server_id,
                   tool_code,
                   name,
                   description,
                   type,
                   input_schema::text AS input_schema_json,
                   output_schema::text AS output_schema_json,
                   config::text AS config_json,
                   timeout_ms,
                   retry_count,
                   requires_confirmation,
                   permission_level,
                   status,
                   created_at,
                   updated_at,
                   deleted_at
            FROM tool_definition
            WHERE id = #{id}
              AND deleted_at IS NULL
            """)
    McpToolDefinitionRow selectVisibleById(@Param("id") Long id);

    @ResultMap("mcpToolDefinitionResult")
    @Select("""
            SELECT id,
                   mcp_server_id,
                   tool_code,
                   name,
                   description,
                   type,
                   input_schema::text AS input_schema_json,
                   output_schema::text AS output_schema_json,
                   config::text AS config_json,
                   timeout_ms,
                   retry_count,
                   requires_confirmation,
                   permission_level,
                   status,
                   created_at,
                   updated_at,
                   deleted_at
            FROM tool_definition
            WHERE id = #{id}
              AND deleted_at IS NULL
            FOR UPDATE
            """)
    McpToolDefinitionRow selectVisibleByIdForUpdate(@Param("id") Long id);

    @ResultMap("mcpToolDefinitionResult")
    @Select("""
            SELECT id,
                   mcp_server_id,
                   tool_code,
                   name,
                   description,
                   type,
                   input_schema::text AS input_schema_json,
                   output_schema::text AS output_schema_json,
                   config::text AS config_json,
                   timeout_ms,
                   retry_count,
                   requires_confirmation,
                   permission_level,
                   status,
                   created_at,
                   updated_at,
                   deleted_at
            FROM tool_definition
            WHERE tool_code = #{toolCode}
              AND deleted_at IS NULL
            """)
    McpToolDefinitionRow selectVisibleByToolCode(@Param("toolCode") String toolCode);

    @Insert("""
            INSERT INTO tool_definition (
                id,
                mcp_server_id,
                tool_code,
                name,
                description,
                type,
                input_schema,
                output_schema,
                config,
                timeout_ms,
                retry_count,
                requires_confirmation,
                permission_level,
                status,
                created_at,
                updated_at,
                deleted_at
            ) VALUES (
                #{id},
                #{mcpServerId},
                #{toolCode},
                #{name},
                #{description},
                #{type},
                #{inputSchemaJson}::jsonb,
                #{outputSchemaJson}::jsonb,
                #{configJson}::jsonb,
                #{timeoutMs},
                #{retryCount},
                #{requiresConfirmation},
                #{permissionLevel},
                #{status},
                #{createdAt},
                #{updatedAt},
                #{deletedAt}
            )
            """)
    int insertMcpTool(McpToolDefinitionRow row);

    @Update("""
            UPDATE tool_definition
            SET name = #{name},
                config = #{configJson}::jsonb,
                timeout_ms = #{timeoutMs},
                status = #{status},
                updated_at = #{updatedAt}
            WHERE id = #{id}
              AND deleted_at IS NULL
            """)
    int updateMcpToolSyncState(
            @Param("id") Long id,
            @Param("name") String name,
            @Param("configJson") String configJson,
            @Param("timeoutMs") int timeoutMs,
            @Param("status") String status,
            @Param("updatedAt") OffsetDateTime updatedAt
    );

    @Update("""
            UPDATE tool_definition
            SET status = #{status},
                updated_at = #{updatedAt}
            WHERE id = #{id}
              AND deleted_at IS NULL
            """)
    int updateMcpToolStatus(
            @Param("id") Long id,
            @Param("status") String status,
            @Param("updatedAt") OffsetDateTime updatedAt
    );

    @Update("""
            UPDATE tool_definition
            SET description = #{description},
                input_schema = #{inputSchemaJson}::jsonb,
                config = #{configJson}::jsonb,
                status = #{status},
                updated_at = #{updatedAt}
            WHERE id = #{id}
              AND deleted_at IS NULL
            """)
    int updateMcpToolAcceptDrift(
            @Param("id") Long id,
            @Param("description") String description,
            @Param("inputSchemaJson") String inputSchemaJson,
            @Param("configJson") String configJson,
            @Param("status") String status,
            @Param("updatedAt") OffsetDateTime updatedAt
    );
}
