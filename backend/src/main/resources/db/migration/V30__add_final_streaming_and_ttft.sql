-- V1.3-B: per-Agent final streaming toggle and LLM streaming TTFT diagnostics.
-- V1-V29 are immutable.

ALTER TABLE agent_app
    ADD COLUMN final_streaming_enabled BOOLEAN;

ALTER TABLE llm_call_log
    ADD COLUMN first_token_latency_ms BIGINT,
    ADD COLUMN streaming_applied BOOLEAN,
    ADD CONSTRAINT ck_llm_call_log_first_token_latency_nonnegative
        CHECK (first_token_latency_ms IS NULL OR first_token_latency_ms >= 0);
