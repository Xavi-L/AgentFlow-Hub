-- V1.1-A: optional per-Agent decision protocol mode override.
-- V1-V24 are immutable. NULL inherits the deployment default (STRICT_JSON unless configured otherwise).
ALTER TABLE agent_app
    ADD COLUMN decision_protocol_mode VARCHAR(32),
    ADD CONSTRAINT ck_agent_app_decision_protocol_mode
        CHECK (decision_protocol_mode IS NULL OR decision_protocol_mode IN ('STRICT_JSON', 'NATIVE_TOOL_CALL'));
