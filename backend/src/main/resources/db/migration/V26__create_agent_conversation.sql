-- V1.1-B: lightweight owner-scoped multi-turn conversation root and task linkage.
-- V1-V25 are immutable. Each conversation turn remains a standard immutable AgentTask.

CREATE TABLE agent_conversation (
    id BIGINT PRIMARY KEY,
    user_id BIGINT NOT NULL,
    agent_id BIGINT NOT NULL,
    title VARCHAR(128) NOT NULL,
    status VARCHAR(32) NOT NULL DEFAULT 'ACTIVE',
    turn_count INT NOT NULL DEFAULT 0,
    last_task_id BIGINT,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    deleted_at TIMESTAMPTZ,

    CONSTRAINT fk_agent_conversation_owner_agent
        FOREIGN KEY (agent_id, user_id) REFERENCES agent_app (id, user_id),
    CONSTRAINT uk_agent_conversation_id_user_agent
        UNIQUE (id, user_id, agent_id),
    CONSTRAINT ck_agent_conversation_title_not_blank
        CHECK (char_length(btrim(title)) > 0 AND char_length(title) <= 128),
    CONSTRAINT ck_agent_conversation_status
        CHECK (status IN ('ACTIVE', 'ARCHIVED')),
    CONSTRAINT ck_agent_conversation_turn_count
        CHECK (turn_count >= 0),
    CONSTRAINT ck_agent_conversation_times
        CHECK (updated_at >= created_at AND (deleted_at IS NULL OR deleted_at >= created_at))
);

CREATE INDEX idx_agent_conversation_user_agent_updated
    ON agent_conversation (user_id, agent_id, updated_at DESC, id DESC)
    WHERE deleted_at IS NULL;

ALTER TABLE agent_task
    ADD COLUMN conversation_id BIGINT,
    ADD COLUMN turn_index INT,
    ADD CONSTRAINT fk_agent_task_conversation
        FOREIGN KEY (conversation_id, user_id, agent_id)
        REFERENCES agent_conversation (id, user_id, agent_id),
    ADD CONSTRAINT ck_agent_task_conversation_turn
        CHECK (
            (conversation_id IS NULL AND turn_index IS NULL)
            OR (conversation_id IS NOT NULL AND turn_index >= 1)
        );

CREATE UNIQUE INDEX uk_agent_task_conversation_turn
    ON agent_task (conversation_id, turn_index)
    WHERE conversation_id IS NOT NULL;

CREATE UNIQUE INDEX uk_agent_task_conversation_active
    ON agent_task (conversation_id)
    WHERE conversation_id IS NOT NULL AND status IN ('QUEUED', 'RUNNING');

CREATE INDEX idx_agent_task_conversation_turn_asc
    ON agent_task (conversation_id, turn_index ASC)
    WHERE conversation_id IS NOT NULL;
