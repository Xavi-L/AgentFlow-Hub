-- V1.2-B: WAITING_APPROVAL persistent state machine, approval_request, demo_support_ticket,
-- and controlled idempotent write tool payment_issue_ticket_create.
-- V1-V27 are immutable.

INSERT INTO tool_definition (
    id,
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
    side_effect_class,
    status,
    created_at,
    updated_at
) VALUES (
    300000000000000001,
    'payment_issue_ticket_create',
    'Payment Issue Ticket Create',
    'Create an idempotent payment issue investigation or refund support ticket for an order. Requires human approval before execution.',
    'BUILTIN',
    '{
      "type": "object",
      "properties": {
        "orderNo": {
          "type": "string",
          "description": "Demo order number, for example order_1024",
          "minLength": 1,
          "maxLength": 64
        },
        "issueType": {
          "type": "string",
          "description": "Category of the payment issue, for example PAYMENT_TIMEOUT, REFUND_REQUEST, CHANNEL_FAILURE, DUPLICATE_CHARGE",
          "minLength": 1,
          "maxLength": 64
        },
        "summary": {
          "type": "string",
          "description": "Concise issue summary grounded in observed order and payment log evidence",
          "minLength": 1,
          "maxLength": 500
        }
      },
      "required": ["orderNo", "issueType", "summary"],
      "additionalProperties": false
    }'::jsonb,
    '{
      "type": "object",
      "properties": {
        "ticketId": {"type": "string"},
        "idempotencyKey": {"type": "string"},
        "orderNo": {"type": "string"},
        "issueType": {"type": "string"},
        "summary": {"type": "string"},
        "status": {"type": "string"},
        "created": {"type": "boolean"},
        "createdAt": {"type": "string"}
      },
      "required": ["ticketId", "idempotencyKey", "orderNo", "issueType", "summary", "status", "created", "createdAt"],
      "additionalProperties": false
    }'::jsonb,
    '{"handler": "paymentIssueTicketCreateTool", "readonly": false}'::jsonb,
    5000,
    0,
    TRUE,
    'HIGH',
    'IDEMPOTENT_WRITE',
    'ACTIVE',
    TIMESTAMPTZ '2026-12-22 12:00:00+08:00',
    TIMESTAMPTZ '2026-12-22 12:00:00+08:00'
);

CREATE TABLE demo_support_ticket (
    id BIGINT PRIMARY KEY,
    idempotency_key VARCHAR(128) NOT NULL,
    user_id BIGINT NOT NULL,
    task_id BIGINT NOT NULL,
    order_no VARCHAR(64) NOT NULL,
    issue_type VARCHAR(64) NOT NULL,
    summary VARCHAR(500) NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'OPEN',
    created_at TIMESTAMPTZ NOT NULL,

    CONSTRAINT uk_demo_support_ticket_idempotency_key UNIQUE (idempotency_key),
    CONSTRAINT fk_demo_support_ticket_user FOREIGN KEY (user_id) REFERENCES app_user (id),
    CONSTRAINT fk_demo_support_ticket_task FOREIGN KEY (task_id) REFERENCES agent_task (id),
    CONSTRAINT ck_demo_support_ticket_idempotency_key_not_blank
        CHECK (char_length(btrim(idempotency_key)) > 0),
    CONSTRAINT ck_demo_support_ticket_order_no_not_blank
        CHECK (char_length(btrim(order_no)) > 0),
    CONSTRAINT ck_demo_support_ticket_issue_type_not_blank
        CHECK (char_length(btrim(issue_type)) > 0),
    CONSTRAINT ck_demo_support_ticket_summary_not_blank
        CHECK (char_length(btrim(summary)) > 0),
    CONSTRAINT ck_demo_support_ticket_status
        CHECK (status IN ('OPEN', 'CLOSED'))
);

CREATE INDEX idx_demo_support_ticket_task
    ON demo_support_ticket (task_id, created_at DESC, id DESC);

CREATE TABLE approval_request (
    id BIGINT PRIMARY KEY,
    task_id BIGINT NOT NULL,
    step_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    tool_id BIGINT NOT NULL,
    tool_code VARCHAR(128) NOT NULL,
    tool_name VARCHAR(128) NOT NULL,
    side_effect_class VARCHAR(32) NOT NULL,
    input_schema_hash CHAR(64) NOT NULL,
    arguments_snapshot JSONB NOT NULL,
    arguments_hash CHAR(64) NOT NULL,
    policy_check_log_id BIGINT NOT NULL,
    status VARCHAR(32) NOT NULL,
    decision_by BIGINT,
    decision_comment VARCHAR(500),
    decided_at TIMESTAMPTZ,
    expires_at TIMESTAMPTZ NOT NULL,
    resume_checkpoint JSONB NOT NULL,
    resume_consumed_at TIMESTAMPTZ,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,

    CONSTRAINT fk_approval_request_step_task
        FOREIGN KEY (step_id, task_id) REFERENCES agent_step (id, task_id),
    CONSTRAINT fk_approval_request_user
        FOREIGN KEY (user_id) REFERENCES app_user (id),
    CONSTRAINT fk_approval_request_tool
        FOREIGN KEY (tool_id) REFERENCES tool_definition (id),
    CONSTRAINT fk_approval_request_policy_log
        FOREIGN KEY (policy_check_log_id) REFERENCES policy_check_log (id),
    CONSTRAINT fk_approval_request_decision_by
        FOREIGN KEY (decision_by) REFERENCES app_user (id),
    CONSTRAINT ck_approval_request_tool_code_not_blank
        CHECK (char_length(btrim(tool_code)) > 0),
    CONSTRAINT ck_approval_request_tool_name_not_blank
        CHECK (char_length(btrim(tool_name)) > 0),
    CONSTRAINT ck_approval_request_side_effect_class
        CHECK (side_effect_class IN ('READ_ONLY', 'IDEMPOTENT_WRITE', 'NON_IDEMPOTENT_WRITE')),
    CONSTRAINT ck_approval_request_input_schema_hash
        CHECK (input_schema_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT ck_approval_request_arguments_snapshot_object
        CHECK (jsonb_typeof(arguments_snapshot) = 'object'),
    CONSTRAINT ck_approval_request_arguments_hash
        CHECK (arguments_hash ~ '^[0-9a-f]{64}$'),
    CONSTRAINT ck_approval_request_resume_checkpoint_object
        CHECK (jsonb_typeof(resume_checkpoint) = 'object'),
    CONSTRAINT ck_approval_request_status
        CHECK (status IN ('PENDING', 'APPROVED', 'REJECTED', 'EXPIRED', 'CANCELLED')),
    CONSTRAINT ck_approval_request_decision_shape
        CHECK (
            (status = 'PENDING' AND decision_by IS NULL AND decided_at IS NULL AND resume_consumed_at IS NULL)
            OR (status IN ('APPROVED', 'REJECTED') AND decision_by IS NOT NULL AND decided_at IS NOT NULL)
            OR (status IN ('EXPIRED', 'CANCELLED') AND decided_at IS NOT NULL)
        ),
    CONSTRAINT ck_approval_request_times
        CHECK (
            expires_at > created_at
            AND updated_at >= created_at
            AND (decided_at IS NULL OR decided_at >= created_at)
            AND (resume_consumed_at IS NULL OR (decided_at IS NOT NULL AND resume_consumed_at >= decided_at))
        )
);

CREATE UNIQUE INDEX uk_approval_request_task_pending
    ON approval_request (task_id)
    WHERE status = 'PENDING';

CREATE INDEX idx_approval_request_user_status_created
    ON approval_request (user_id, status, created_at DESC, id DESC);

CREATE INDEX idx_approval_request_pending_expires
    ON approval_request (expires_at ASC, id ASC)
    WHERE status = 'PENDING';

CREATE INDEX idx_approval_request_task_created
    ON approval_request (task_id, created_at ASC, id ASC);

-- Extend agent_task lifecycle constraints to support WAITING_APPROVAL, APPROVAL_EXPIRED,
-- and resumed QUEUED tasks (started_at IS NOT NULL when re-enqueued after approval decision).
ALTER TABLE agent_task DROP CONSTRAINT ck_agent_task_status;
ALTER TABLE agent_task ADD CONSTRAINT ck_agent_task_status
    CHECK (status IN ('QUEUED', 'RUNNING', 'WAITING_APPROVAL', 'COMPLETED', 'FAILED', 'CANCELLED', 'TIMED_OUT'));

ALTER TABLE agent_task DROP CONSTRAINT ck_agent_task_termination_reason;
ALTER TABLE agent_task ADD CONSTRAINT ck_agent_task_termination_reason
    CHECK (termination_reason IS NULL OR termination_reason IN (
        'ANSWERED', 'MAX_DECISION_TURNS', 'MAX_TOOL_CALLS',
        'TOKEN_BUDGET_EXHAUSTED', 'DEADLINE_EXCEEDED', 'APPROVAL_EXPIRED',
        'USER_CANCELLED', 'SYSTEM_ERROR'
    ));

ALTER TABLE agent_task DROP CONSTRAINT ck_agent_task_status_shape;
ALTER TABLE agent_task ADD CONSTRAINT ck_agent_task_status_shape
    CHECK (
        (status = 'QUEUED'
            AND phase IS NULL
            AND termination_reason IS NULL
            AND completed_at IS NULL)
        OR
        (status = 'RUNNING'
            AND phase IS NOT NULL
            AND termination_reason IS NULL
            AND started_at IS NOT NULL
            AND completed_at IS NULL)
        OR
        (status = 'WAITING_APPROVAL'
            AND phase IS NULL
            AND termination_reason IS NULL
            AND started_at IS NOT NULL
            AND completed_at IS NULL)
        OR
        (status IN ('COMPLETED', 'FAILED', 'CANCELLED', 'TIMED_OUT')
            AND phase IS NULL
            AND termination_reason IS NOT NULL
            AND completed_at IS NOT NULL)
    );

ALTER TABLE agent_task DROP CONSTRAINT ck_agent_task_terminal_reason_mapping;
ALTER TABLE agent_task ADD CONSTRAINT ck_agent_task_terminal_reason_mapping
    CHECK (
        (status = 'COMPLETED' AND termination_reason IN (
            'ANSWERED', 'MAX_DECISION_TURNS', 'MAX_TOOL_CALLS'
        ))
        OR (status = 'FAILED' AND termination_reason IN (
            'TOKEN_BUDGET_EXHAUSTED', 'SYSTEM_ERROR'
        ))
        OR (status = 'CANCELLED' AND termination_reason = 'USER_CANCELLED')
        OR (status = 'TIMED_OUT' AND termination_reason IN ('DEADLINE_EXCEEDED', 'APPROVAL_EXPIRED'))
        OR (status IN ('QUEUED', 'RUNNING', 'WAITING_APPROVAL') AND termination_reason IS NULL)
    );

ALTER TABLE agent_task DROP CONSTRAINT ck_agent_task_result_shape;
ALTER TABLE agent_task ADD CONSTRAINT ck_agent_task_result_shape
    CHECK (
        (status IN ('QUEUED', 'RUNNING', 'WAITING_APPROVAL', 'CANCELLED', 'TIMED_OUT')
            AND final_answer IS NULL
            AND error_code IS NULL
            AND error_message IS NULL)
        OR
        (status = 'COMPLETED'
            AND final_answer IS NOT NULL
            AND final_answer !~ '^[[:space:]]*$'
            AND error_code IS NULL
            AND error_message IS NULL)
        OR
        (status = 'FAILED'
            AND final_answer IS NULL
            AND error_code IS NOT NULL
            AND error_code !~ '^[[:space:]]*$'
            AND error_message IS NOT NULL
            AND error_message !~ '^[[:space:]]*$')
    );

DROP INDEX uk_agent_task_conversation_active;
CREATE UNIQUE INDEX uk_agent_task_conversation_active
    ON agent_task (conversation_id)
    WHERE conversation_id IS NOT NULL AND status IN ('QUEUED', 'RUNNING', 'WAITING_APPROVAL');

ALTER TABLE agent_task_event DROP CONSTRAINT ck_agent_task_event_type;
ALTER TABLE agent_task_event ADD CONSTRAINT ck_agent_task_event_type
    CHECK (event_type IN (
        'TASK_CREATED', 'TASK_STARTED', 'PHASE_CHANGED', 'RAG_FINISHED',
        'DECISION_FINISHED', 'TOOL_STARTED', 'TOOL_FINISHED',
        'APPROVAL_REQUIRED', 'APPROVAL_RESOLVED',
        'FINAL_GENERATION_STARTED', 'ANSWER_CHUNK', 'TASK_COMPLETED',
        'TASK_FAILED', 'TASK_CANCELLED', 'TASK_TIMED_OUT'
    ));
