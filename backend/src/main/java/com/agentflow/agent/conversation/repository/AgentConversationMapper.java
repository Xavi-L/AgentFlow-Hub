package com.agentflow.agent.conversation.repository;

import com.agentflow.agent.conversation.model.AgentConversation;
import java.time.OffsetDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** Owner-scoped persistence for V1.1-B Agent conversations. */
@Mapper
public interface AgentConversationMapper {

    @Insert("""
            INSERT INTO agent_conversation (
                id, user_id, agent_id, title, status, turn_count, last_task_id,
                created_at, updated_at, deleted_at
            ) VALUES (
                #{conversation.id}, #{conversation.userId}, #{conversation.agentId},
                #{conversation.title}, #{conversation.status}, #{conversation.turnCount},
                #{conversation.lastTaskId}, #{conversation.createdAt}, #{conversation.updatedAt},
                #{conversation.deletedAt}
            )
            """)
    int insertConversation(@Param("conversation") AgentConversation conversation);

    @Select("""
            SELECT id, user_id, agent_id, title, status, turn_count, last_task_id,
                   created_at, updated_at, deleted_at
            FROM agent_conversation
            WHERE id = #{conversationId}
              AND user_id = #{userId}
              AND deleted_at IS NULL
            """)
    AgentConversation selectVisibleOwnedById(
            @Param("conversationId") long conversationId,
            @Param("userId") long userId
    );

    @Select("""
            SELECT id, user_id, agent_id, title, status, turn_count, last_task_id,
                   created_at, updated_at, deleted_at
            FROM agent_conversation
            WHERE id = #{conversationId}
              AND user_id = #{userId}
              AND deleted_at IS NULL
            FOR UPDATE
            """)
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE, timeout = 5)
    AgentConversation selectVisibleOwnedByIdForUpdate(
            @Param("conversationId") long conversationId,
            @Param("userId") long userId
    );

    @Select("""
            SELECT id, user_id, agent_id, title, status, turn_count, last_task_id,
                   created_at, updated_at, deleted_at
            FROM agent_conversation
            WHERE id = #{conversationId}
              AND user_id = #{userId}
              AND agent_id = #{agentId}
              AND deleted_at IS NULL
            FOR UPDATE
            """)
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE, timeout = 5)
    AgentConversation selectVisibleOwnedByIdAndAgentForUpdate(
            @Param("conversationId") long conversationId,
            @Param("userId") long userId,
            @Param("agentId") long agentId
    );

    @Select("""
            SELECT id, user_id, agent_id, title, status, turn_count, last_task_id,
                   created_at, updated_at, deleted_at
            FROM agent_conversation
            WHERE user_id = #{userId}
              AND agent_id = #{agentId}
              AND deleted_at IS NULL
            ORDER BY updated_at DESC, id DESC
            LIMIT #{limit} OFFSET #{offset}
            """)
    List<AgentConversation> selectVisibleOwnedPageByAgent(
            @Param("userId") long userId,
            @Param("agentId") long agentId,
            @Param("limit") int limit,
            @Param("offset") long offset
    );

    @Select("""
            SELECT COUNT(*)
            FROM agent_conversation
            WHERE user_id = #{userId}
              AND agent_id = #{agentId}
              AND deleted_at IS NULL
            """)
    long countVisibleOwnedByAgent(
            @Param("userId") long userId,
            @Param("agentId") long agentId
    );

    @Update("""
            UPDATE agent_conversation
            SET title = #{title},
                status = #{status},
                updated_at = #{updatedAt}
            WHERE id = #{conversationId}
              AND user_id = #{userId}
              AND deleted_at IS NULL
            """)
    int updateOwnedMetadata(
            @Param("conversationId") long conversationId,
            @Param("userId") long userId,
            @Param("title") String title,
            @Param("status") String status,
            @Param("updatedAt") OffsetDateTime updatedAt
    );

    @Update("""
            UPDATE agent_conversation
            SET title = #{title},
                turn_count = #{turnCount},
                last_task_id = #{lastTaskId},
                updated_at = #{updatedAt}
            WHERE id = #{conversationId}
              AND user_id = #{userId}
              AND agent_id = #{agentId}
              AND deleted_at IS NULL
            """)
    int recordNewTurn(
            @Param("conversationId") long conversationId,
            @Param("userId") long userId,
            @Param("agentId") long agentId,
            @Param("title") String title,
            @Param("turnCount") int turnCount,
            @Param("lastTaskId") long lastTaskId,
            @Param("updatedAt") OffsetDateTime updatedAt
    );

    @Update("""
            UPDATE agent_conversation
            SET deleted_at = #{deletedAt},
                updated_at = GREATEST(updated_at, #{deletedAt})
            WHERE id = #{conversationId}
              AND user_id = #{userId}
              AND deleted_at IS NULL
            """)
    int softDeleteOwned(
            @Param("conversationId") long conversationId,
            @Param("userId") long userId,
            @Param("deletedAt") OffsetDateTime deletedAt
    );
}
