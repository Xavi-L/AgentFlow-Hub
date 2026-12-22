package com.agentflow.agent.task.dto;

import com.agentflow.agent.task.model.AgentTask;

/** Public conversation linkage projected onto Task and Trace.task when a task belongs to a conversation. */
public record TaskConversationResponse(String conversationId, int turnIndex) {
    public static TaskConversationResponse from(AgentTask task) {
        if (task == null || task.getConversationId() == null || task.getTurnIndex() == null) {
            return null;
        }
        return new TaskConversationResponse(task.getConversationId().toString(), task.getTurnIndex());
    }
}
