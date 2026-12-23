package com.agentflow.agent.approval.model;

/** Lifecycle statuses of a durable {@code approval_request} record. */
public enum ApprovalStatus {
    PENDING,
    APPROVED,
    REJECTED,
    EXPIRED,
    CANCELLED;

    public boolean isTerminal() {
        return this != PENDING;
    }
}
