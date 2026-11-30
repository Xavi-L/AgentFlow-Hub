package com.agentflow.mcp.repository;

import com.agentflow.mcp.model.McpServer;
import com.agentflow.mcp.model.McpToolCountsRow;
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

/** Persistence boundary for controlled MCP server registry rows. */
@Mapper
public interface McpServerMapper {

    @Insert("""
            INSERT INTO mcp_server (
                id,
                server_code,
                name,
                description,
                transport_type,
                endpoint_url,
                auth_type,
                auth_header_name,
                secret_ref,
                timeout_ms,
                max_tools,
                status,
                last_synced_at,
                last_sync_status,
                last_sync_error,
                created_by,
                created_at,
                updated_at,
                deleted_at
            ) VALUES (
                #{id},
                #{serverCode},
                #{name},
                #{description},
                #{transportType},
                #{endpointUrl},
                #{authType},
                #{authHeaderName},
                #{secretRef},
                #{timeoutMs},
                #{maxTools},
                #{status},
                #{lastSyncedAt},
                #{lastSyncStatus},
                #{lastSyncError},
                #{createdBy},
                #{createdAt},
                #{updatedAt},
                #{deletedAt}
            )
            """)
    int insertServer(McpServer server);

    @Results(id = "mcpServerResult", value = {
            @Result(id = true, property = "id", column = "id"),
            @Result(property = "serverCode", column = "server_code"),
            @Result(property = "name", column = "name"),
            @Result(property = "description", column = "description"),
            @Result(property = "transportType", column = "transport_type"),
            @Result(property = "endpointUrl", column = "endpoint_url"),
            @Result(property = "authType", column = "auth_type"),
            @Result(property = "authHeaderName", column = "auth_header_name"),
            @Result(property = "secretRef", column = "secret_ref"),
            @Result(property = "timeoutMs", column = "timeout_ms"),
            @Result(property = "maxTools", column = "max_tools"),
            @Result(property = "status", column = "status"),
            @Result(property = "lastSyncedAt", column = "last_synced_at"),
            @Result(property = "lastSyncStatus", column = "last_sync_status"),
            @Result(property = "lastSyncError", column = "last_sync_error"),
            @Result(property = "createdBy", column = "created_by"),
            @Result(property = "createdAt", column = "created_at"),
            @Result(property = "updatedAt", column = "updated_at"),
            @Result(property = "deletedAt", column = "deleted_at")
    })
    @Select("""
            SELECT id,
                   server_code,
                   name,
                   description,
                   transport_type,
                   endpoint_url,
                   auth_type,
                   auth_header_name,
                   secret_ref,
                   timeout_ms,
                   max_tools,
                   status,
                   last_synced_at,
                   last_sync_status,
                   last_sync_error,
                   created_by,
                   created_at,
                   updated_at,
                   deleted_at
            FROM mcp_server
            WHERE id = #{id}
              AND deleted_at IS NULL
            """)
    McpServer selectVisibleById(@Param("id") Long id);

    @ResultMap("mcpServerResult")
    @Select("""
            SELECT id,
                   server_code,
                   name,
                   description,
                   transport_type,
                   endpoint_url,
                   auth_type,
                   auth_header_name,
                   secret_ref,
                   timeout_ms,
                   max_tools,
                   status,
                   last_synced_at,
                   last_sync_status,
                   last_sync_error,
                   created_by,
                   created_at,
                   updated_at,
                   deleted_at
            FROM mcp_server
            WHERE id = #{id}
              AND deleted_at IS NULL
            FOR UPDATE
            """)
    McpServer selectVisibleByIdForUpdate(@Param("id") Long id);

    @ResultMap("mcpServerResult")
    @Select("""
            SELECT id,
                   server_code,
                   name,
                   description,
                   transport_type,
                   endpoint_url,
                   auth_type,
                   auth_header_name,
                   secret_ref,
                   timeout_ms,
                   max_tools,
                   status,
                   last_synced_at,
                   last_sync_status,
                   last_sync_error,
                   created_by,
                   created_at,
                   updated_at,
                   deleted_at
            FROM mcp_server
            WHERE server_code = #{serverCode}
              AND deleted_at IS NULL
            """)
    McpServer selectVisibleByServerCode(@Param("serverCode") String serverCode);

    @Select("""
            <script>
            SELECT COUNT(*)
            FROM mcp_server
            WHERE deleted_at IS NULL
            <if test="status != null and status != ''">
              AND status = #{status}
            </if>
            <if test="keyword != null and keyword != ''">
              AND (server_code ILIKE '%' || #{keyword} || '%'
                   OR name ILIKE '%' || #{keyword} || '%')
            </if>
            </script>
            """)
    long countVisible(
            @Param("status") String status,
            @Param("keyword") String keyword
    );

    @ResultMap("mcpServerResult")
    @Select("""
            <script>
            SELECT id,
                   server_code,
                   name,
                   description,
                   transport_type,
                   endpoint_url,
                   auth_type,
                   auth_header_name,
                   secret_ref,
                   timeout_ms,
                   max_tools,
                   status,
                   last_synced_at,
                   last_sync_status,
                   last_sync_error,
                   created_by,
                   created_at,
                   updated_at,
                   deleted_at
            FROM mcp_server
            WHERE deleted_at IS NULL
            <if test="status != null and status != ''">
              AND status = #{status}
            </if>
            <if test="keyword != null and keyword != ''">
              AND (server_code ILIKE '%' || #{keyword} || '%'
                   OR name ILIKE '%' || #{keyword} || '%')
            </if>
            ORDER BY created_at DESC, id DESC
            LIMIT #{limit} OFFSET #{offset}
            </script>
            """)
    List<McpServer> selectPageVisible(
            @Param("status") String status,
            @Param("keyword") String keyword,
            @Param("limit") int limit,
            @Param("offset") int offset
    );

    @Update("""
            UPDATE mcp_server
            SET name = #{name},
                description = #{description},
                endpoint_url = #{endpointUrl},
                auth_type = #{authType},
                auth_header_name = #{authHeaderName},
                secret_ref = #{secretRef},
                timeout_ms = #{timeoutMs},
                max_tools = #{maxTools},
                updated_at = #{updatedAt}
            WHERE id = #{id}
              AND deleted_at IS NULL
            """)
    int updateConfig(McpServer server);

    @Update("""
            UPDATE mcp_server
            SET status = #{status},
                updated_at = #{updatedAt}
            WHERE id = #{id}
              AND deleted_at IS NULL
            """)
    int updateStatus(
            @Param("id") Long id,
            @Param("status") String status,
            @Param("updatedAt") OffsetDateTime updatedAt
    );

    @Update("""
            UPDATE mcp_server
            SET last_synced_at = #{lastSyncedAt},
                last_sync_status = #{lastSyncStatus},
                last_sync_error = #{lastSyncError},
                updated_at = #{updatedAt}
            WHERE id = #{id}
              AND deleted_at IS NULL
            """)
    int updateSyncOutcome(
            @Param("id") Long id,
            @Param("lastSyncedAt") OffsetDateTime lastSyncedAt,
            @Param("lastSyncStatus") String lastSyncStatus,
            @Param("lastSyncError") String lastSyncError,
            @Param("updatedAt") OffsetDateTime updatedAt
    );

    @Results(id = "mcpToolCountsResult", value = {
            @Result(property = "mcpServerId", column = "mcp_server_id"),
            @Result(property = "total", column = "total"),
            @Result(property = "active", column = "active"),
            @Result(property = "disabled", column = "disabled"),
            @Result(property = "drifted", column = "drifted"),
            @Result(property = "missing", column = "missing")
    })
    @Select("""
            <script>
            SELECT mcp_server_id,
                   COUNT(*) AS total,
                   COUNT(*) FILTER (WHERE status = 'ACTIVE') AS active,
                   COUNT(*) FILTER (WHERE status = 'DISABLED') AS disabled,
                   COUNT(*) FILTER (
                       WHERE COALESCE((config ->> 'schemaDrifted')::boolean, false)
                   ) AS drifted,
                   COUNT(*) FILTER (
                       WHERE COALESCE((config ->> 'remoteMissing')::boolean, false)
                   ) AS missing
            FROM tool_definition
            WHERE type = 'MCP'
              AND deleted_at IS NULL
              AND mcp_server_id IN
              <foreach collection="serverIds" item="serverId" open="(" separator="," close=")">
                #{serverId}
              </foreach>
            GROUP BY mcp_server_id
            </script>
            """)
    List<McpToolCountsRow> selectToolCountsByServerIds(
            @Param("serverIds") List<Long> serverIds
    );
}
