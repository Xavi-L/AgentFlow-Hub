-- V1.3-A: PostgreSQL native lexical search (tsvector + pg_trgm), retrieval mode override,
-- and Hybrid/Rerank diagnostic columns on rag_retrieval_log.
-- V1-V28 are immutable.

CREATE EXTENSION IF NOT EXISTS pg_trgm;

CREATE INDEX idx_knowledge_chunk_content_tsv
    ON knowledge_chunk
    USING GIN (to_tsvector('simple', content));

CREATE INDEX idx_knowledge_chunk_content_trgm
    ON knowledge_chunk
    USING GIN (content gin_trgm_ops);

ALTER TABLE agent_app
    ADD COLUMN retrieval_mode VARCHAR(32),
    ADD CONSTRAINT ck_agent_app_retrieval_mode
        CHECK (retrieval_mode IS NULL OR retrieval_mode IN ('VECTOR_ONLY', 'HYBRID_RRF', 'HYBRID_RRF_RERANK'));

ALTER TABLE rag_retrieval_log
    ADD COLUMN retrieval_mode VARCHAR(32),
    ADD COLUMN vector_candidate_count INT,
    ADD COLUMN lexical_candidate_count INT,
    ADD COLUMN rerank_applied BOOLEAN,
    ADD COLUMN rerank_model VARCHAR(128),
    ADD COLUMN vector_latency_ms BIGINT,
    ADD COLUMN lexical_latency_ms BIGINT,
    ADD COLUMN rerank_latency_ms BIGINT,
    ADD CONSTRAINT ck_rag_retrieval_log_retrieval_mode
        CHECK (retrieval_mode IS NULL OR retrieval_mode IN ('VECTOR_ONLY', 'HYBRID_RRF', 'HYBRID_RRF_RERANK')),
    ADD CONSTRAINT ck_rag_retrieval_log_stage_counts
        CHECK (
            (vector_candidate_count IS NULL OR vector_candidate_count >= 0)
            AND (lexical_candidate_count IS NULL OR lexical_candidate_count >= 0)
        ),
    ADD CONSTRAINT ck_rag_retrieval_log_rerank_model_not_blank
        CHECK (rerank_model IS NULL OR char_length(btrim(rerank_model)) > 0),
    ADD CONSTRAINT ck_rag_retrieval_log_stage_latencies
        CHECK (
            (vector_latency_ms IS NULL OR vector_latency_ms >= 0)
            AND (lexical_latency_ms IS NULL OR lexical_latency_ms >= 0)
            AND (rerank_latency_ms IS NULL OR rerank_latency_ms >= 0)
        );
