-- V1.3-C: Explicit opt-in decision repair (LLM_DECISION_REPAIR / DECISION_REPAIR).
-- Synchronizes V19 agent_step / llm_call_log constraints, generated column expected_step_type,
-- and composite foreign key fk_llm_call_log_step_task_type without modifying V1..V30.

ALTER TABLE agent_app
    ADD COLUMN decision_repair_enabled BOOLEAN;

ALTER TABLE llm_call_log
    DROP CONSTRAINT fk_llm_call_log_step_task_type;

ALTER TABLE llm_call_log
    DROP CONSTRAINT ck_llm_call_log_call_type;

ALTER TABLE agent_step
    DROP CONSTRAINT ck_agent_step_type;

ALTER TABLE agent_step
    ADD CONSTRAINT ck_agent_step_type
        CHECK (step_type IN (
            'PRE_RETRIEVAL', 'LLM_DECISION', 'LLM_DECISION_REPAIR', 'TOOL_CALL', 'LLM_FINAL_GENERATION'
        ));

ALTER TABLE llm_call_log
    DROP COLUMN expected_step_type;

ALTER TABLE llm_call_log
    ADD COLUMN expected_step_type VARCHAR(32) GENERATED ALWAYS AS (
        CASE call_type
            WHEN 'DECISION' THEN 'LLM_DECISION'
            WHEN 'DECISION_REPAIR' THEN 'LLM_DECISION_REPAIR'
            WHEN 'FINAL_GENERATION' THEN 'LLM_FINAL_GENERATION'
        END
    ) STORED;

ALTER TABLE llm_call_log
    ADD CONSTRAINT ck_llm_call_log_call_type
        CHECK (call_type IN ('DECISION', 'DECISION_REPAIR', 'FINAL_GENERATION'));

ALTER TABLE llm_call_log
    ADD CONSTRAINT fk_llm_call_log_step_task_type
        FOREIGN KEY (step_id, task_id, expected_step_type)
        REFERENCES agent_step (id, task_id, step_type);
