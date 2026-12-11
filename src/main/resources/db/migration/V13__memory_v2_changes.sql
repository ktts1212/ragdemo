-- P2-D2b: Memory V2 minimal data foundation (additive only)

ALTER TABLE long_term_memories ADD COLUMN IF NOT EXISTS deleted_at TIMESTAMP NULL;

ALTER TABLE long_term_memories DROP CONSTRAINT IF EXISTS ck_ltm_status;
ALTER TABLE long_term_memories ADD CONSTRAINT ck_ltm_status
    CHECK (status IN ('ACTIVE', 'SUPERSEDED', 'INVALIDATED', 'CONFLICT', 'REVOKED'));

CREATE TABLE IF NOT EXISTS memory_evidence_refs (
    memory_id BIGINT NOT NULL REFERENCES long_term_memories (memory_id),
    principal_id VARCHAR(128) NOT NULL,
    conversation_id VARCHAR(64) NOT NULL,
    message_id VARCHAR(64) NOT NULL,
    run_id VARCHAR(64),
    created_at TIMESTAMP NOT NULL DEFAULT NOW(),
    PRIMARY KEY (memory_id, message_id)
);

CREATE INDEX IF NOT EXISTS idx_mer_principal_conv
    ON memory_evidence_refs (principal_id, conversation_id);

CREATE TABLE IF NOT EXISTS memory_change_receipts (
    receipt_id BIGSERIAL PRIMARY KEY,
    principal_id VARCHAR(128) NOT NULL,
    source VARCHAR(16) NOT NULL,
    idempotency_key VARCHAR(128) NOT NULL,
    request_hash VARCHAR(64) NOT NULL,
    outcome VARCHAR(32) NOT NULL,
    memory_id BIGINT,
    memory_version INT,
    created_at TIMESTAMP NOT NULL DEFAULT NOW(),
    CONSTRAINT uk_mcr_scope UNIQUE (principal_id, source, idempotency_key)
);
