-- V1.2-A: tool side-effect classification and durable policy check audit log.
-- V1-V26 are immutable.

ALTER TABLE tool_definition
    ADD COLUMN side_effect_class VARCHAR(32) NOT NULL DEFAULT 'READ_ONLY',
    ADD CONSTRAINT ck_tool_definition_side_effect_class
        CHECK (side_effect_class IN ('READ_ONLY', 'IDEMPOTENT_WRITE', 'NON_IDEMPOTENT_WRITE'));

CREATE TABLE policy_check_log (
    id BIGINT PRIMARY KEY,
    task_id BIGINT NOT NULL,
    step_id BIGINT NOT NULL,
    tool_id BIGINT NOT NULL,
    tool_code VARCHAR(128) NOT NULL,
    policy_version VARCHAR(64) NOT NULL,
    decision VARCHAR(32) NOT NULL,
    policy_codes JSONB NOT NULL,
    safe_reason VARCHAR(500) NOT NULL,
    input_fingerprint CHAR(64) NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,

    CONSTRAINT fk_policy_check_log_step_task
        FOREIGN KEY (step_id, task_id) REFERENCES agent_step (id, task_id),
    CONSTRAINT fk_policy_check_log_tool
        FOREIGN KEY (tool_id) REFERENCES tool_definition (id),
    CONSTRAINT ck_policy_check_log_tool_code_not_blank
        CHECK (char_length(btrim(tool_code)) > 0),
    CONSTRAINT ck_policy_check_log_policy_version_not_blank
        CHECK (char_length(btrim(policy_version)) > 0),
    CONSTRAINT ck_policy_check_log_decision
        CHECK (decision IN ('ALLOW', 'ALLOW_WITH_WARNING', 'BLOCK', 'REQUIRE_APPROVAL')),
    CONSTRAINT ck_policy_check_log_policy_codes_array
        CHECK (jsonb_typeof(policy_codes) = 'array' AND jsonb_array_length(policy_codes) > 0),
    CONSTRAINT ck_policy_check_log_safe_reason_not_blank
        CHECK (char_length(btrim(safe_reason)) > 0),
    CONSTRAINT ck_policy_check_log_input_fingerprint
        CHECK (input_fingerprint ~ '^[0-9a-f]{64}$')
);

CREATE INDEX idx_policy_check_log_task_created_id
    ON policy_check_log (task_id, created_at, id);

CREATE INDEX idx_policy_check_log_step_id
    ON policy_check_log (step_id, id);
