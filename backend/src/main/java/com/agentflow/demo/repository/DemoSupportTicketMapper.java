package com.agentflow.demo.repository;

import com.agentflow.demo.model.DemoSupportTicket;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;

/** Database-enforced idempotent persistence for {@code demo_support_ticket}. */
@Mapper
public interface DemoSupportTicketMapper {

    @Insert("""
            INSERT INTO demo_support_ticket (
                id, idempotency_key, user_id, task_id, order_no, issue_type, summary, status, created_at
            ) VALUES (
                #{id}, #{idempotencyKey}, #{userId}, #{taskId}, #{orderNo}, #{issueType}, #{summary},
                #{status}, #{createdAt}
            )
            ON CONFLICT (idempotency_key) DO NOTHING
            """)
    int insertIdempotent(DemoSupportTicket ticket);

    @Results(id = "demoSupportTicketResult", value = {
            @Result(id = true, property = "id", column = "id"),
            @Result(property = "idempotencyKey", column = "idempotency_key"),
            @Result(property = "userId", column = "user_id"),
            @Result(property = "taskId", column = "task_id"),
            @Result(property = "orderNo", column = "order_no"),
            @Result(property = "issueType", column = "issue_type"),
            @Result(property = "summary", column = "summary"),
            @Result(property = "status", column = "status"),
            @Result(property = "createdAt", column = "created_at")
    })
    @Select("""
            SELECT id, idempotency_key, user_id, task_id, order_no, issue_type, summary, status, created_at
            FROM demo_support_ticket
            WHERE idempotency_key = #{idempotencyKey}
            """)
    @Options(useCache = false)
    DemoSupportTicket selectByIdempotencyKey(@Param("idempotencyKey") String idempotencyKey);

    @ResultMap("demoSupportTicketResult")
    @Select("""
            SELECT id, idempotency_key, user_id, task_id, order_no, issue_type, summary, status, created_at
            FROM demo_support_ticket
            WHERE task_id = #{taskId}
            ORDER BY created_at DESC, id DESC
            """)
    @Options(useCache = false)
    List<DemoSupportTicket> selectByTaskId(@Param("taskId") long taskId);
}
